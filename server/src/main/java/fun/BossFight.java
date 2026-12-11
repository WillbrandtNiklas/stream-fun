package fun;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinDef.LPARAM;
import com.sun.jna.platform.win32.WinDef.LRESULT;
import com.sun.jna.platform.win32.WinDef.WPARAM;
import com.sun.jna.platform.win32.WinUser;
import com.sun.jna.platform.win32.WinUser.HHOOK;
import com.sun.jna.platform.win32.WinUser.KBDLLHOOKSTRUCT;
import com.sun.jna.platform.win32.WinUser.LowLevelKeyboardProc;
import com.sun.jna.platform.win32.WinUser.MSG;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.awt.geom.*;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import javax.swing.JPanel;
import javax.swing.JWindow;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import org.springframework.stereotype.Component;

/**
 * Streich/Minispiel: ein "Space War"-Bosskampf im Neon-Stil über ALLE Monitore. Ein riesiger,
 * fieser Kopf schwebt umher (auch von Monitor zu Monitor) und schickt fliegende Hände, die auf den
 * Spieler zustürmen und schießen. Theos Raumschiff folgt der Maus und feuert automatisch auf den Kopf.
 *
 * ECHTE Effekte (bewusst, einvernehmlich): Die Super-Attacke des Bosses löst ein echtes Alt+F4 auf dem
 * Vordergrundfenster aus. Wer stirbt (Schiff-HP auf 0), löst ein echtes Herunterfahren mit Countdown aus.
 * BEIDES ist jederzeit per Strg+G abbrechbar (globaler Tastatur-Hook) – Strg+G beendet den Kampf sofort
 * und bricht ein eingeleitetes Herunterfahren ab (shutdown /a). Auch /api/boss-stop bricht alles ab.
 *
 * Mehrere transparente Fenster (eines pro Monitor) rendern dieselbe Spielwelt in globalen
 * Bildschirmkoordinaten. Alles läuft auf dem Swing-EDT, ~30 Bilder/s.
 */
@Component
public class BossFight {
    // Neon-Palette
    private static final Color CYAN = new Color(0x05D9E8);
    private static final Color PINK = new Color(0xFF2A6D);
    private static final Color RED = new Color(0xFF0033);
    private static final Color YELLOW = new Color(0xFCEE0A);
    private static final Color PURPLE = new Color(0x7A04EB);

    // Für alle Stufen gleich
    private static final double SHIP_R = 17;
    private static final int SHUTDOWN_SECS = 30;      // Countdown bis zum echten Herunterfahren

    /**
     * Schwierigkeitsstufen von leicht bis extrem. Jede Stufe legt die komplette Balance fest.
     * Wichtig: superEvery steuert, wie oft die ECHTE Super-Attacke (Alt+F4) kommt – auf LEICHT selten
     * und mit langer Vorwarnung, auf EXTREM oft und mit kurzer. Der Shutdown-Countdown bei einer
     * Niederlage bleibt bewusst auf allen Stufen gleich (SHUTDOWN_SECS), damit genug Zeit zum Abbrechen bleibt.
     */
    public enum Difficulty {
        //       Spieler Boss  Feuer Spieler- Gegner-  Hand-   Hand- max   Super-  Super- Geschoss- Salven-
        //       -HP     -HP   (ms)  schaden  treffer  stoß    HP    Hände alle(s) warn   tempo×    basis
        LEICHT (   160,   600,  110,   22,      5,      10,     40,   1,    35,     4.0,   0.75,     8),
        MITTEL (   110,  1000,  150,   15,      8,      16,     55,   2,    24,     3.0,   1.00,    10),
        SCHWER (    90,  1500,  165,   13,     11,      22,     70,   3,    17,     2.2,   1.20,    12),
        EXTREM (    70,  2200,  185,   11,     15,      30,     85,   4,    11,     1.4,   1.45,    14);

        final int playerHp, bossHp, fireMs, maxHands, baseSalvo;
        final double pBulletDmg, eBulletHit, handDashHit, handHp, superEvery, superWarn, bulletSpeed;

        Difficulty(int playerHp, int bossHp, int fireMs, double pBulletDmg, double eBulletHit,
                   double handDashHit, double handHp, int maxHands, double superEvery,
                   double superWarn, double bulletSpeed, int baseSalvo) {
            this.playerHp = playerHp; this.bossHp = bossHp; this.fireMs = fireMs;
            this.pBulletDmg = pBulletDmg; this.eBulletHit = eBulletHit; this.handDashHit = handDashHit;
            this.handHp = handHp; this.maxHands = maxHands; this.superEvery = superEvery;
            this.superWarn = superWarn; this.bulletSpeed = bulletSpeed; this.baseSalvo = baseSalvo;
        }

        /** Tolerant aus einem Query-Parameter lesen; unbekannt -> MITTEL. */
        public static Difficulty from(String s) {
            if (s != null) {
                for (Difficulty d : values()) if (d.name().equalsIgnoreCase(s.trim())) return d;
            }
            return MITTEL;
        }
    }

    private enum Phase { INTRO, FIGHT, WIN, DYING }

    private Difficulty diff = Difficulty.MITTEL;
    private double playerMaxHp, bossMaxHp;

    private final List<ScreenWin> wins = new ArrayList<>();
    private Rectangle world;      // Vereinigung aller Monitore (globale Koordinaten)
    private Rectangle primary;    // Hauptmonitor (für HUD/Texte)
    private Timer timer;
    private long lastNanos;
    private double time;          // Sekunden seit Start
    private Robot robot;
    private final KeyHook hook = new KeyHook();

    private Phase phase;
    private double phaseT;        // Sekunden in der aktuellen Phase
    private double shutdownAt;    // phaseT-Wert, bei dem heruntergefahren wird (DYING)
    private boolean shutdownArmed;

    // Spieler
    private double shipX, shipY, playerHp, fireCd, hitFlash;
    // Boss
    private double bossX, bossY, bossTX, bossTY, bossHp, bossHit, retargetCd, shootCd, mouth;
    private double superCd, superWarnLeft;
    private boolean superActive;
    private double shake;         // Bildschirm-Rütteln

    private final List<Hand> hands = new ArrayList<>();
    private final List<Bullet> pBullets = new ArrayList<>();
    private final List<Bullet> eBullets = new ArrayList<>();
    private final List<Particle> parts = new ArrayList<>();
    private double handSpawnCd;

    private Font bigFont, hudFont, smallFont;

    /**
     * Startet den Bosskampf auf der gewählten Stufe (oder frischt einen laufenden nicht an – einmal
     * gestartet, läuft er bis Sieg/Tod/Abbruch).
     */
    public synchronized void start(Difficulty difficulty) {
        runEdt(() -> { if (wins.isEmpty()) { diff = difficulty != null ? difficulty : Difficulty.MITTEL; open(); } });
    }

    /** Bricht den Kampf sofort ab und annulliert ein eingeleitetes Herunterfahren. */
    public synchronized void stop() {
        runEdt(this::close);
    }

    private static void runEdt(Runnable r) {
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else SwingUtilities.invokeLater(r);
    }

    private void open() {
        try { robot = new Robot(); } catch (AWTException e) { robot = null; }
        var ge = GraphicsEnvironment.getLocalGraphicsEnvironment();
        GraphicsDevice primaryDev = ge.getDefaultScreenDevice();
        world = new Rectangle();
        for (GraphicsDevice d : ge.getScreenDevices()) world = world.union(d.getDefaultConfiguration().getBounds());
        primary = primaryDev.getDefaultConfiguration().getBounds();

        boolean consolas = java.util.Arrays.asList(ge.getAvailableFontFamilyNames()).contains("Consolas");
        String mono = consolas ? "Consolas" : Font.MONOSPACED;
        int ph = Math.max(600, primary.height);
        bigFont = new Font(mono, Font.BOLD, Math.max(44, ph / 12));
        hudFont = new Font(mono, Font.BOLD, Math.max(16, ph / 46));
        smallFont = new Font(mono, Font.BOLD, Math.max(12, ph / 70));

        for (GraphicsDevice d : ge.getScreenDevices()) {
            Rectangle b = d.getDefaultConfiguration().getBounds();
            JWindow w = new JWindow(d.getDefaultConfiguration());
            w.setAlwaysOnTop(true);
            w.setFocusableWindowState(false); // stiehlt keinen Fokus; Strg+G läuft über den globalen Hook
            w.setBounds(b);
            ScreenWin sw = new ScreenWin(w, b, d.equals(primaryDev));
            GamePanel p = new GamePanel(sw);
            boolean transl = d.isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT);
            if (transl) { w.setBackground(new Color(0, 0, 0, 0)); p.setOpaque(false); }
            else { p.setOpaque(true); p.setBackground(Color.BLACK); }
            w.setContentPane(p);
            w.setVisible(true);
            setClickThrough(w); // Overlay schluckt keine Klicks (Schiff folgt der Maus, Feuer automatisch)
            wins.add(sw);
        }

        // Zustand setzen
        time = 0;
        setPhase(Phase.INTRO);
        playerMaxHp = diff.playerHp; bossMaxHp = diff.bossHp;
        playerHp = playerMaxHp;
        bossHp = bossMaxHp;
        Point m = MouseInfo.getPointerInfo().getLocation();
        shipX = m.x; shipY = m.y;
        bossX = primary.x + primary.width / 2.0;
        bossY = primary.y + primary.height * 0.28;
        bossTX = bossX; bossTY = bossY;
        superCd = diff.superEvery;
        hands.clear(); pBullets.clear(); eBullets.clear(); parts.clear();
        hook.install();

        lastNanos = System.nanoTime();
        timer = new Timer(33, e -> tick()); // ~30 Bilder/s
        timer.start();
    }

    private void close() {
        if (timer != null) { timer.stop(); timer = null; }
        hook.uninstall();
        abortShutdown(); // annulliert ein evtl. laufendes echtes Herunterfahren
        for (ScreenWin s : wins) s.window.dispose();
        wins.clear();
        robot = null;
    }

    private void setPhase(Phase p) { phase = p; phaseT = 0; }

    /** WS_EX_TRANSPARENT etc. – Klicks gehen durch das Overlay hindurch. */
    private static void setClickThrough(JWindow w) {
        try {
            HWND hwnd = new HWND(Native.getWindowPointer(w));
            User32 u = User32.INSTANCE;
            int ex = u.GetWindowLong(hwnd, WinUser.GWL_EXSTYLE);
            ex |= WinUser.WS_EX_LAYERED | WinUser.WS_EX_TRANSPARENT | 0x80 /* TOOLWINDOW */ | 0x08000000 /* NOACTIVATE */;
            u.SetWindowLong(hwnd, WinUser.GWL_EXSTYLE, ex);
        } catch (Throwable ignored) { }
    }

    // ---------------------------------------------------------------- Spiel-Logik

    private void tick() {
        long now = System.nanoTime();
        double dt = Math.min(0.05, (now - lastNanos) / 1e9);
        lastNanos = now;
        time += dt;
        phaseT += dt;
        shake = Math.max(0, shake - dt * 2.5);
        hitFlash = Math.max(0, hitFlash - dt * 3);
        bossHit = Math.max(0, bossHit - dt * 5);

        // Schiff folgt der Maus (global, ohne Fokus)
        Point m = MouseInfo.getPointerInfo().getLocation();
        shipX = m.x; shipY = m.y;

        switch (phase) {
            case INTRO -> {
                bossY += (primary.y + primary.height * 0.26 - bossY) * Math.min(1, dt * 2);
                if (phaseT > 2.5) setPhase(Phase.FIGHT);
            }
            case FIGHT -> updateFight(dt);
            case WIN -> { updateParticles(dt); if (phaseT > 4.5) { close(); return; } }
            case DYING -> {
                updateParticles(dt);
                if (shutdownArmed && phaseT >= shutdownAt) { shutdownArmed = false; /* Windows übernimmt */ }
            }
        }
        for (ScreenWin s : wins) s.window.getContentPane().repaint();
    }

    private void updateFight(double dt) {
        var r = ThreadLocalRandom.current();

        // Boss umherbewegen (auch über Monitorgrenzen)
        retargetCd -= dt;
        if (retargetCd <= 0 || Math.hypot(bossTX - bossX, bossTY - bossY) < 60) {
            retargetCd = r.nextDouble(1.6, 3.2);
            bossTX = r.nextDouble(world.x + world.width * 0.12, world.x + world.width * 0.88);
            bossTY = r.nextDouble(world.y + world.height * 0.12, world.y + world.height * 0.55);
        }
        double bs = superActive ? 70 : 150;
        bossX += clamp((bossTX - bossX), -bs * dt, bs * dt);
        bossY += clamp((bossTY - bossY), -bs * dt, bs * dt);
        mouth = Math.max(0, mouth - dt * 2);

        // Super-Attacke
        if (superWarnLeft > 0) {
            superWarnLeft -= dt;
            if (superWarnLeft <= 0) fireSuper();
        } else {
            superCd -= dt;
            if (superCd <= 0) { superCd = diff.superEvery; superWarnLeft = diff.superWarn; superActive = true; shake = 1; }
        }

        // Boss schießt radiale Salven
        shootCd -= dt;
        if (shootCd <= 0 && superWarnLeft <= 0) {
            shootCd = r.nextDouble(2.0, 3.0);
            int n = diff.baseSalvo + (int) ((1 - bossHp / bossMaxHp) * 10); // wird mit sinkender HP dichter
            double base = r.nextDouble(Math.PI * 2), spd = 300 * diff.bulletSpeed;
            for (int i = 0; i < n; i++) {
                double a = base + i * (Math.PI * 2 / n);
                eBullets.add(new Bullet(bossX, bossY, Math.cos(a) * spd, Math.sin(a) * spd, 9, PINK));
            }
            mouth = 1;
            // zusätzlich ein gezielter Fächer auf den Spieler
            double aim = Math.atan2(shipY - bossY, shipX - bossX);
            for (int i = -2; i <= 2; i++) {
                double a = aim + i * 0.16;
                eBullets.add(new Bullet(bossX, bossY, Math.cos(a) * 360 * diff.bulletSpeed, Math.sin(a) * 360 * diff.bulletSpeed, 8, RED));
            }
        }

        // Hände spawnen
        handSpawnCd -= dt;
        if (handSpawnCd <= 0 && hands.size() < diff.maxHands) {
            handSpawnCd = r.nextDouble(2.5, 4.5);
            double side = r.nextBoolean() ? -1 : 1;
            hands.add(new Hand(bossX + side * 260, bossY + r.nextDouble(-60, 120), diff.handHp));
        }
        for (Hand h : hands) updateHand(h, dt);
        hands.removeIf(h -> h.hp <= 0 || h.dead);

        // Spieler feuert automatisch auf den Kopf
        fireCd -= dt;
        if (fireCd <= 0) {
            fireCd = diff.fireMs / 1000.0;
            double a = Math.atan2(bossY - shipY, bossX - shipX);
            double spread = (r.nextDouble() - 0.5) * 0.12;
            pBullets.add(new Bullet(shipX, shipY, Math.cos(a + spread) * 900, Math.sin(a + spread) * 900, 7, CYAN));
        }

        moveBullets(pBullets, dt);
        moveBullets(eBullets, dt);
        updateParticles(dt);

        // Treffer: Spielergeschosse -> Boss / Hände
        double bossR = bossRadius();
        for (Iterator<Bullet> it = pBullets.iterator(); it.hasNext(); ) {
            Bullet b = it.next();
            boolean hitSomething = false;
            for (Hand h : hands) {
                if (!h.dead && Math.hypot(b.x - h.x, b.y - h.y) < h.r) {
                    h.hp -= diff.pBulletDmg; h.flash = 1; burst(b.x, b.y, CYAN, 4); hitSomething = true;
                    if (h.hp <= 0) { h.dead = true; burst(h.x, h.y, PINK, 24); }
                    break;
                }
            }
            if (!hitSomething && Math.hypot(b.x - bossX, b.y - bossY) < bossR) {
                bossHp -= diff.pBulletDmg; bossHit = 1; burst(b.x, b.y, CYAN, 3); hitSomething = true;
            }
            if (hitSomething || b.off(world)) it.remove();
        }

        // Treffer: Gegnergeschosse -> Spieler
        for (Iterator<Bullet> it = eBullets.iterator(); it.hasNext(); ) {
            Bullet b = it.next();
            if (Math.hypot(b.x - shipX, b.y - shipY) < SHIP_R + b.r) { damagePlayer(diff.eBulletHit); burst(b.x, b.y, RED, 6); it.remove(); }
            else if (b.off(world)) it.remove();
        }

        if (bossHp <= 0) { bossHp = 0; win(); }
        else if (playerHp <= 0) { playerHp = 0; die(); }
    }

    private void updateHand(Hand h, double dt) {
        var r = ThreadLocalRandom.current();
        h.flash = Math.max(0, h.flash - dt * 4);
        switch (h.state) {
            case 0 -> { // anfliegen auf eine Position seitlich/über dem Spieler
                double tx = shipX + (h.x < shipX ? -1 : 1) * 220, ty = shipY - 160;
                h.x += (tx - h.x) * Math.min(1, dt * 1.6);
                h.y += (ty - h.y) * Math.min(1, dt * 1.6);
                h.cd -= dt;
                if (h.cd <= 0) {
                    h.cd = r.nextDouble(1.8, 3.2);
                    if (r.nextBoolean()) { h.state = 1; h.dx = shipX; h.dy = shipY; h.t = 0; } // Sturzflug
                    else { // gezielte Schüsse
                        double a = Math.atan2(shipY - h.y, shipX - h.x);
                        double hs = 420 * diff.bulletSpeed;
                        for (int i = -1; i <= 1; i++)
                            eBullets.add(new Bullet(h.x, h.y, Math.cos(a + i * 0.12) * hs, Math.sin(a + i * 0.12) * hs, 7, PURPLE));
                    }
                }
            }
            case 1 -> { // Sturzflug auf die gemerkte Spielerposition, dann zurück
                h.t += dt;
                double k = h.t / 0.55;
                if (k < 1) {
                    h.x += (h.dx - h.x) * Math.min(1, dt * 6);
                    h.y += (h.dy - h.y) * Math.min(1, dt * 6);
                    if (Math.hypot(h.x - shipX, h.y - shipY) < h.r + SHIP_R) { damagePlayer(diff.handDashHit); h.state = 2; h.t = 0; }
                } else { h.state = 2; h.t = 0; }
            }
            case 2 -> { // zurück Richtung Boss
                h.t += dt;
                h.x += (bossX - h.x) * Math.min(1, dt * 2.2);
                h.y += (bossY - h.y) * Math.min(1, dt * 2.2);
                if (h.t > 0.8) { h.state = 0; h.cd = r.nextDouble(1.2, 2.4); }
            }
        }
    }

    private void fireSuper() {
        superActive = false;
        shake = 1.3;
        hitFlash = 1;
        // Schockwelle
        for (int i = 0; i < 40; i++) {
            double a = i * (Math.PI * 2 / 40);
            parts.add(new Particle(bossX, bossY, Math.cos(a) * 520, Math.sin(a) * 520, 0.6, YELLOW));
        }
        // ECHTES Alt+F4 auf dem Vordergrundfenster
        if (robot != null) {
            try {
                robot.keyPress(KeyEvent.VK_ALT);
                robot.delay(60);
                robot.keyPress(KeyEvent.VK_F4);
                robot.delay(60);
                robot.keyRelease(KeyEvent.VK_F4);
                robot.delay(20);
                robot.keyRelease(KeyEvent.VK_ALT);
            } catch (Throwable ignored) { }
        }
    }

    private void damagePlayer(double d) { playerHp -= d; hitFlash = Math.max(hitFlash, 0.6); shake = Math.max(shake, 0.5); }

    private void win() {
        setPhase(Phase.WIN);
        burst(bossX, bossY, YELLOW, 120);
        for (int i = 0; i < 60; i++) {
            double a = ThreadLocalRandom.current().nextDouble(Math.PI * 2), s = ThreadLocalRandom.current().nextDouble(120, 620);
            parts.add(new Particle(bossX, bossY, Math.cos(a) * s, Math.sin(a) * s, 1.6, i % 2 == 0 ? YELLOW : CYAN));
        }
    }

    /** Niederlage: echtes Herunterfahren mit Countdown einleiten (per Strg+G / stop abbrechbar). */
    private void die() {
        setPhase(Phase.DYING);
        shake = 1.5; hitFlash = 1;
        burst(shipX, shipY, CYAN, 60);
        shutdownAt = SHUTDOWN_SECS;
        shutdownArmed = true;
        try {
            new ProcessBuilder("shutdown", "/s", "/t", String.valueOf(SHUTDOWN_SECS),
                    "/c", "Boss besiegt. System wird heruntergefahren. (Strg+G zum Abbrechen)").start();
        } catch (Throwable t) {
            shutdownArmed = false; // ohne echtes Herunterfahren bleibt es bei der Anzeige
        }
    }

    private void abortShutdown() {
        if (!shutdownArmed) return;
        shutdownArmed = false;
        try { new ProcessBuilder("shutdown", "/a").start(); } catch (Throwable ignored) { }
    }

    private void moveBullets(List<Bullet> list, double dt) {
        for (Bullet b : list) { b.x += b.vx * dt; b.y += b.vy * dt; }
    }

    private void updateParticles(double dt) {
        for (Particle p : parts) { p.x += p.vx * dt; p.y += p.vy * dt; p.vx *= 0.96; p.vy *= 0.96; p.life -= dt; }
        parts.removeIf(p -> p.life <= 0);
    }

    private void burst(double x, double y, Color c, int n) {
        var r = ThreadLocalRandom.current();
        for (int i = 0; i < n; i++) {
            double a = r.nextDouble(Math.PI * 2), s = r.nextDouble(60, 320);
            parts.add(new Particle(x, y, Math.cos(a) * s, Math.sin(a) * s, r.nextDouble(0.3, 0.9), c));
        }
    }

    private double bossRadius() { return Math.max(140, primary.height * 0.18) * (superActive ? 1.15 : 1.0); }

    private static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }

    // ---------------------------------------------------------------- Zeichnen

    private final class GamePanel extends JPanel {
        private final ScreenWin sw;
        GamePanel(ScreenWin sw) { this.sw = sw; setDoubleBuffered(true); }

        @Override protected void paintComponent(Graphics g0) {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0;
            int w = getWidth(), h = getHeight();
            if (!isOpaque()) { // transparenten Puffer leeren
                Composite old = g.getComposite();
                g.setComposite(AlphaComposite.Clear);
                g.fillRect(0, 0, w, h);
                g.setComposite(old);
            }
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            // leichter dunkler Schleier nur während des Kampfes, damit die Neon-Elemente lesbar sind
            if (phase == Phase.DYING) g.setColor(new Color(40, 0, 0, (int) (170 + 60 * Math.sin(time * 6))));
            else g.setColor(new Color(4, 2, 12, 120));
            g.fillRect(0, 0, w, h);
            if (hitFlash > 0) { g.setColor(new Color(255, 40, 60, (int) (120 * hitFlash))); g.fillRect(0, 0, w, h); }

            // in Weltkoordinaten zeichnen (plus Rüttel-Versatz)
            Graphics2D gw = (Graphics2D) g.create();
            double sx = shake > 0 ? (Math.random() - 0.5) * 16 * shake : 0;
            double sy = shake > 0 ? (Math.random() - 0.5) * 16 * shake : 0;
            gw.translate(-sw.bounds.x + sx, -sw.bounds.y + sy);
            drawWorld(gw);
            gw.dispose();

            if (sw.primary) drawHud(g); // HUD/Texte nur auf dem Hauptmonitor
        }

        private void drawWorld(Graphics2D g) {
            for (Particle p : parts) {
                float a = (float) Math.max(0, Math.min(1, p.life * 1.4));
                g.setColor(alpha(p.c, (int) (255 * a)));
                double r = 3 + 3 * a;
                g.fill(new Ellipse2D.Double(p.x - r, p.y - r, 2 * r, 2 * r));
            }
            for (Bullet b : eBullets) drawBullet(g, b);
            for (Bullet b : pBullets) drawBullet(g, b);
            if (phase != Phase.WIN) drawBoss(g);
            for (Hand h : hands) if (!h.dead) drawHand(g, h);
            if (phase != Phase.DYING && phase != Phase.WIN) drawShip(g);
        }

        private void drawBullet(Graphics2D g, Bullet b) {
            g.setColor(alpha(b.c, 90));
            g.fill(new Ellipse2D.Double(b.x - b.r * 1.8, b.y - b.r * 1.8, b.r * 3.6, b.r * 3.6));
            g.setColor(b.c);
            g.fill(new Ellipse2D.Double(b.x - b.r, b.y - b.r, b.r * 2, b.r * 2));
            g.setColor(Color.WHITE);
            g.fill(new Ellipse2D.Double(b.x - b.r * 0.4, b.y - b.r * 0.4, b.r * 0.8, b.r * 0.8));
        }

        private void drawShip(Graphics2D g) {
            AffineTransform old = g.getTransform();
            g.translate(shipX, shipY);
            double a = Math.atan2(bossY - shipY, bossX - shipX) + Math.PI / 2; // Nase zeigt zum Boss
            g.rotate(a);
            // Triebwerksflamme
            double fl = 10 + 8 * Math.random();
            g.setColor(alpha(YELLOW, 200));
            g.fill(new Path2D.Double() {{ moveTo(-6, 14); lineTo(0, 14 + fl); lineTo(6, 14); closePath(); }});
            // Rumpf
            Path2D body = new Path2D.Double();
            body.moveTo(0, -20); body.lineTo(14, 16); body.lineTo(0, 9); body.lineTo(-14, 16); body.closePath();
            g.setColor(new Color(10, 20, 30));
            g.fill(body);
            g.setStroke(new BasicStroke(2.4f));
            g.setColor(CYAN);
            g.draw(body);
            g.setColor(Color.WHITE);
            g.fill(new Ellipse2D.Double(-3, -6, 6, 10));
            g.setTransform(old);
            // Zielring
            g.setStroke(new BasicStroke(1.4f));
            g.setColor(alpha(CYAN, 90));
            g.draw(new Ellipse2D.Double(shipX - SHIP_R, shipY - SHIP_R, SHIP_R * 2, SHIP_R * 2));
        }

        private void drawBoss(Graphics2D g) {
            double R = bossRadius();
            boolean warn = superWarnLeft > 0;
            Color edge = warn && ((int) (time * 12) % 2 == 0) ? RED : (bossHit > 0 ? Color.WHITE : PINK);
            // Aura
            g.setColor(alpha(warn ? RED : PURPLE, 60));
            g.fill(new Ellipse2D.Double(bossX - R * 1.25, bossY - R * 1.25, R * 2.5, R * 2.5));
            // Kopf
            RoundRectangle2D head = new RoundRectangle2D.Double(bossX - R, bossY - R * 1.05, R * 2, R * 2.1, R * 0.7, R * 0.7);
            g.setColor(new Color(16, 6, 24, 245));
            g.fill(head);
            g.setStroke(new BasicStroke(5f));
            g.setColor(edge);
            g.draw(head);
            // Hörner
            g.setColor(edge);
            g.fill(tri(bossX - R * 0.75, bossY - R * 0.95, bossX - R * 0.2, bossY - R * 0.7, bossX - R * 1.05, bossY - R * 1.5));
            g.fill(tri(bossX + R * 0.75, bossY - R * 0.95, bossX + R * 0.2, bossY - R * 0.7, bossX + R * 1.05, bossY - R * 1.5));
            // Augen (böse, nach innen geneigt)
            double ey = bossY - R * 0.2, ex = R * 0.42, ew = R * 0.5, eh = R * 0.32;
            for (int s = -1; s <= 1; s += 2) {
                Path2D eye = new Path2D.Double();
                eye.moveTo(bossX + s * ex - s * ew / 2, ey - eh / 2);
                eye.lineTo(bossX + s * ex + s * ew / 2, ey);
                eye.lineTo(bossX + s * ex - s * ew / 2, ey + eh / 2);
                eye.closePath();
                g.setColor(alpha(warn ? RED : YELLOW, 220));
                g.fill(eye);
                g.setColor(Color.WHITE);
                g.fill(new Ellipse2D.Double(bossX + s * ex - R * 0.06, ey - R * 0.06, R * 0.12, R * 0.12));
            }
            // Mund (öffnet sich beim Schießen) – zackig
            double mw = R * 1.1, my = bossY + R * 0.45, mh = R * (0.12 + 0.4 * mouth);
            Path2D mouthP = new Path2D.Double();
            mouthP.moveTo(bossX - mw / 2, my);
            int teeth = 7;
            for (int i = 0; i <= teeth; i++) {
                double tx = bossX - mw / 2 + mw * i / teeth;
                mouthP.lineTo(tx, my + (i % 2 == 0 ? mh : 0));
            }
            for (int i = teeth; i >= 0; i--) {
                double tx = bossX - mw / 2 + mw * i / teeth;
                mouthP.lineTo(tx, my + mh + (i % 2 == 0 ? 0 : mh));
            }
            mouthP.closePath();
            g.setColor(new Color(0, 0, 0, 230));
            g.fill(mouthP);
            g.setStroke(new BasicStroke(3f));
            g.setColor(edge);
            g.draw(mouthP);
        }

        private void drawHand(Graphics2D g, Hand h) {
            AffineTransform old = g.getTransform();
            g.translate(h.x, h.y);
            double a = Math.atan2(shipY - h.y, shipX - h.x) + Math.PI / 2;
            g.rotate(a);
            double s = h.r / 34.0;
            g.scale(s, s);
            Color edge = h.flash > 0 ? Color.WHITE : (h.state == 1 ? RED : CYAN);
            // Handfläche
            RoundRectangle2D palm = new RoundRectangle2D.Double(-24, -6, 48, 40, 18, 18);
            g.setColor(new Color(14, 8, 22, 240));
            g.fill(palm);
            // Finger
            for (int i = -2; i <= 1; i++) {
                RoundRectangle2D fg = new RoundRectangle2D.Double(i * 11 - 4, -30, 9, 30, 8, 8);
                g.setColor(new Color(14, 8, 22, 240));
                g.fill(fg);
                g.setStroke(new BasicStroke(2.2f));
                g.setColor(edge);
                g.draw(fg);
            }
            // Daumen
            RoundRectangle2D thumb = new RoundRectangle2D.Double(20, 0, 24, 10, 8, 8);
            g.setColor(new Color(14, 8, 22, 240));
            g.fill(thumb);
            g.setStroke(new BasicStroke(2.4f));
            g.setColor(edge);
            g.draw(thumb);
            g.draw(palm);
            g.setTransform(old);
            // kleiner HP-Strich über der Hand
            if (h.hp < h.maxHp) {
                g.setColor(new Color(0, 0, 0, 160));
                g.fillRect((int) (h.x - h.r), (int) (h.y - h.r - 10), (int) (h.r * 2), 4);
                g.setColor(PINK);
                g.fillRect((int) (h.x - h.r), (int) (h.y - h.r - 10), (int) (h.r * 2 * h.hp / h.maxHp), 4);
            }
        }

        // ---------------------------------------------------------- HUD / Texte

        private void drawHud(Graphics2D g) {
            int px = primary.x, py = primary.y, pw = primary.width, phh = primary.height;

            // Boss-HP oben
            if (phase == Phase.FIGHT || phase == Phase.INTRO) {
                int bw = (int) (pw * 0.5), bx = px + (pw - bw) / 2, by = py + 28;
                g.setFont(smallFont);
                g.setColor(PINK);
                g.drawString("☠ BOSS · " + diff.name(), bx, by - 6);
                g.setColor(new Color(0, 0, 0, 180));
                g.fillRect(bx, by, bw, 16);
                g.setColor(PINK);
                g.fillRect(bx, by, (int) (bw * Math.max(0, bossHp / bossMaxHp)), 16);
                g.setStroke(new BasicStroke(2f));
                g.setColor(Color.WHITE);
                g.drawRect(bx, by, bw, 16);
            }

            // Spieler-HP + Strg+G-Hinweis unten
            if (phase != Phase.WIN) {
                int bw = (int) (pw * 0.28), bx = px + 40, by = py + phh - 60;
                g.setFont(smallFont);
                g.setColor(CYAN);
                g.drawString("SCHIFF", bx, by - 6);
                g.setColor(new Color(0, 0, 0, 180));
                g.fillRect(bx, by, bw, 18);
                g.setColor(playerHp < playerMaxHp * 0.3 ? RED : CYAN);
                g.fillRect(bx, by, (int) (bw * Math.max(0, playerHp / playerMaxHp)), 18);
                g.setColor(Color.WHITE);
                g.setStroke(new BasicStroke(2f));
                g.drawRect(bx, by, bw, 18);
            }
            g.setFont(smallFont);
            g.setColor(alpha(YELLOW, 220));
            String hint = "STRG+G = ABBRUCH";
            g.drawString(hint, px + pw - 40 - g.getFontMetrics().stringWidth(hint), py + phh - 44);

            // Phasen-Texte
            if (phase == Phase.INTRO) {
                centerBig(g, "⚠ BOSS ERKANNT", RED, 1 - Math.abs(phaseT - 1.2) / 1.5);
            } else if (phase == Phase.FIGHT && superWarnLeft > 0) {
                centerBig(g, "!! SUPER-ATTACKE !!", RED, 1);
                g.setFont(hudFont);
                g.setColor(YELLOW);
                String s2 = "Fenster werden geschlossen – STRG+G";
                g.drawString(s2, px + (pw - g.getFontMetrics().stringWidth(s2)) / 2, py + phh / 2 + bigFont.getSize());
            } else if (phase == Phase.WIN) {
                centerBig(g, "GEWONNEN!", YELLOW, 1);
            } else if (phase == Phase.DYING) {
                int left = Math.max(0, (int) Math.ceil(shutdownAt - phaseT));
                centerBig(g, "SYSTEM OVERLOAD", RED, 1);
                g.setFont(bigFont.deriveFont((float) bigFont.getSize() * 1.4f));
                g.setColor(Color.WHITE);
                String c = "HERUNTERFAHREN IN " + left;
                g.drawString(c, px + (pw - g.getFontMetrics().stringWidth(c)) / 2, py + phh / 2 + bigFont.getSize() * 2);
                g.setFont(hudFont);
                g.setColor(YELLOW);
                String s2 = "STRG+G zum Abbrechen";
                g.drawString(s2, px + (pw - g.getFontMetrics().stringWidth(s2)) / 2, py + phh / 2 + bigFont.getSize() * 3);
            }
        }

        private void centerBig(Graphics2D g, String s, Color c, double alpha) {
            g.setFont(bigFont);
            FontMetrics fm = g.getFontMetrics();
            int x = primary.x + (primary.width - fm.stringWidth(s)) / 2;
            int y = primary.y + primary.height / 2;
            int a = (int) (255 * Math.max(0, Math.min(1, alpha)));
            g.setColor(new Color(0, 0, 0, (int) (a * 0.6)));
            g.drawString(s, x + 3, y + 3);
            g.setColor(alpha(c, a));
            g.drawString(s, x, y);
        }
    }

    private static Color alpha(Color c, int a) {
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), Math.max(0, Math.min(255, a)));
    }

    private static Path2D tri(double x1, double y1, double x2, double y2, double x3, double y3) {
        Path2D p = new Path2D.Double();
        p.moveTo(x1, y1); p.lineTo(x2, y2); p.lineTo(x3, y3); p.closePath();
        return p;
    }

    // ---------------------------------------------------------------- Objekte

    private record ScreenWin(JWindow window, Rectangle bounds, boolean primary) { }

    private static final class Bullet {
        double x, y, vx, vy, r; Color c;
        Bullet(double x, double y, double vx, double vy, double r, Color c) {
            this.x = x; this.y = y; this.vx = vx; this.vy = vy; this.r = r; this.c = c;
        }
        boolean off(Rectangle w) { return x < w.x - 80 || x > w.x + w.width + 80 || y < w.y - 80 || y > w.y + w.height + 80; }
    }

    private static final class Hand {
        double x, y, hp, maxHp, r = 40, cd = 1.2, flash, t, dx, dy;
        int state; // 0 anfliegen, 1 Sturzflug, 2 zurück
        boolean dead;
        Hand(double x, double y, double hp) { this.x = x; this.y = y; this.hp = hp; this.maxHp = hp; }
    }

    private static final class Particle {
        double x, y, vx, vy, life; Color c;
        Particle(double x, double y, double vx, double vy, double life, Color c) {
            this.x = x; this.y = y; this.vx = vx; this.vy = vy; this.life = life; this.c = c;
        }
    }

    // ---------------------------------------------------------------- Globaler Strg+G-Hook

    /** Globaler Low-Level-Tastaturhook: Strg+G bricht den Kampf (und ein laufendes Herunterfahren) ab. */
    private final class KeyHook {
        private HHOOK hhk;
        private Thread thread;
        private volatile boolean running;
        private LowLevelKeyboardProc proc; // stark referenzieren, sonst GC

        void install() {
            if (running) return;
            running = true;
            thread = new Thread(() -> {
                User32 u = User32.INSTANCE;
                proc = (int nCode, WPARAM wParam, KBDLLHOOKSTRUCT info) -> {
                    if (nCode >= 0) {
                        int msg = wParam.intValue();
                        if ((msg == WinUser.WM_KEYDOWN || msg == 0x0104 /* WM_SYSKEYDOWN */) && info.vkCode == 0x47 /* G */) {
                            boolean ctrl = (u.GetAsyncKeyState(0x11) & 0x8000) != 0; // VK_CONTROL
                            if (ctrl) SwingUtilities.invokeLater(BossFight.this::stop);
                        }
                    }
                    return u.CallNextHookEx(hhk, nCode, wParam, new LPARAM(Pointer.nativeValue(info.getPointer())));
                };
                try {
                    hhk = u.SetWindowsHookEx(WinUser.WH_KEYBOARD_LL, proc, Kernel32.INSTANCE.GetModuleHandle(null), 0);
                } catch (Throwable t) { hhk = null; }
                MSG msg = new MSG();
                while (running) {
                    try { u.PeekMessage(msg, null, 0, 0, 1 /* PM_REMOVE */); Thread.sleep(5); }
                    catch (InterruptedException e) { break; }
                    catch (Throwable t) { break; }
                }
            }, "boss-keyhook");
            thread.setDaemon(true);
            thread.start();
        }

        void uninstall() {
            running = false;
            try { if (hhk != null) { User32.INSTANCE.UnhookWindowsHookEx(hhk); hhk = null; } } catch (Throwable ignored) { }
            proc = null;
        }
    }
}
