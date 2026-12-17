package fun;

import java.awt.*;
import java.awt.geom.Path2D;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.JPanel;
import javax.swing.JWindow;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import org.springframework.stereotype.Component;

/**
 * Streich: Cyberpunk-"Fake-Hack" im Neon-Anime-Look. Über alle Monitore schweben – auf transparentem
 * Grund, der Desktop bleibt sichtbar – mehrere überlappende Fake-Terminalfenster mit abgeschrägten
 * Ecken, in denen erkennbar fiktive Befehle scrollen (jedes mit eigenem Tempo und Befehls-Pool).
 * Nachrichten von der Webseite erscheinen in eigenen, gut lesbaren Fenstern ("EINGEHENDE NACHRICHT")
 * mit Glitch-Einblendung und Schreibmaschineneffekt. Blendet sich nach Ablauf selbst aus.
 * Alles läuft auf dem Swing-EDT, ~20 Bilder/s.
 */
@Component
public class HackOverlay {
    // Neon-Palette: Säuregelb, Pink, Signalrot, Cyan
    private static final Color YELLOW = new Color(0xFCEE0A);
    private static final Color PINK = new Color(0xFF2A6D);
    private static final Color RED = new Color(0xFF003C);
    private static final Color CYAN = new Color(0x05D9E8);
    private static final Color TEXT = new Color(0x9FF4FF);
    private static final Color TERM_BG = new Color(12, 8, 18, 250);
    private static final Color MSG_BG = new Color(14, 6, 16);         // solide, nicht transparent
    private static final Color MSG_BAR = new Color(26, 8, 22);
    private static final int MAX_MESSAGES = 4;
    private static final long TYPE_NS_PER_CHAR = 33_000_000L;         // ~30 Zeichen/s
    private static final long MS = 1_000_000L;

    /** Ein Terminal-Typ: Titel, Prompt, Akzentfarbe, Grundtempo (ms je Zeile), Befehls-Pool. "PROG:" = Fortschrittsbalken. */
    private record Kind(String title, String prompt, Color accent, int baseMs, String[] pool) { }

    private static final Kind[] KINDS = {
            new Kind("root@target: ~/exploit", "root@target:~/exploit# ", YELLOW, 210, new String[]{
                    "$ ./exploit --target {ip} --payload chaos.bin",
                    "[*] sending payload ... {n} bytes",
                    "[+] shell spawned (pid {n})",
                    "PROG:brute-forcing password",
                    "[+] password found: passwort123 (schon wieder??)",
                    "[*] escalating privileges ...",
                    "[+] uid=0(root) gid=0(root) groups=0(root),42(snacks)",
                    "$ sudo make me a sandwich",
                    "[+] okay.",
                    "$ rm -rf /hausaufgaben",
                    "[*] downloading more RAM ... {pct}%",
                    "[!] warning: hacker too powerful",
                    "$ chmod 777 /dev/kaffeemaschine"}),
            new Kind("C:\\WINDOWS\\system32\\cmd.exe", "C:\\WINDOWS\\system32>", CYAN, 280, new String[]{
                    "C:\\WINDOWS\\system32> net user theo /grant:alles",
                    "Der Befehl wurde erfolgreich gehackt.",
                    "C:\\WINDOWS\\system32> ipconfig /hackall",
                    "   IPv4-Adresse . . . . . . . . : {ip}",
                    "C:\\> tasklist | findstr obs64.exe",
                    "obs64.exe              {n} Console    1    {n} K",
                    "C:\\> taskkill /im langeweile.exe /f",
                    "ERFOLGREICH: Prozess \"langeweile.exe\" wurde beendet.",
                    "PROG:Kopiere Memes nach C:\\Windows",
                    "C:\\> format z: /lol /y",
                    "Datenträgerbezeichnung: STREAM_PC",
                    "C:\\> ping mainframe.hack -t",
                    "Antwort von {ip}: Bytes=32 Zeit={d}ms TTL=1337"}),
            new Kind("netscan", "netscan> ", PINK, 130, new String[]{
                    "$ nmap -sS -p- {ip}",
                    "PORT      STATE SERVICE",
                    "{port}/tcp  open  {svc}",
                    "{port}/tcp  open  {svc}",
                    "Host {ip} is up (0.00{d}s latency)",
                    "MAC Address: {mac} (Toaster Inc.)",
                    "[*] scanning subnet {ip}/24 ...",
                    "Nmap done: 256 IP addresses ({d} hosts up)",
                    "PROG:ping sweep",
                    "[!] firewall detected ... ignoring it"}),
            new Kind("data_exfil", "exfil> ", RED, 95, new String[]{
                    "{addr}  {hx} {hx} {hx} {hx}  {asc}",
                    "{addr}  {hx} {hx} {hx} {hx}  {asc}",
                    "{addr}  {hx} {hx} {hx} {hx}  {asc}",
                    "[>] uploading browser_tabs.zip ({n} KB)",
                    "PROG:exfil ~/katzenbilder/",
                    "[+] access webcam: GRANTED",
                    "[+] access microphone: GRANTED",
                    "[!] access snack drawer: DENIED",
                    "[>] sending to mainframe {ip}:{port}"}),
            new Kind("decrypt.py", ">>> ", YELLOW, 230, new String[]{
                    "decrypting block {n}/4096 ... OK",
                    "key candidate: 0x{hex}",
                    "PROG:AES-256 knacken",
                    "[+] key found: 0x{hex}{hex}",
                    "plaintext: \"bitte nicht weitersagen\"",
                    "plaintext: \"geheime pizza-bestellung\"",
                    "[*] rotating quantum flux capacitor ...",
                    "[!] entropy too high, adding more entropy"}),
            new Kind("kernel.log", "$ ", CYAN, 360, new String[]{
                    "[{ts}] usb 1-{d}: new device 'Gummiente' detected",
                    "[{ts}] firewall: disabled by user 'h4x0r'",
                    "[{ts}] cpu{d}: temperature above 'spicy'",
                    "[{ts}] Out of memory: killed process 'langeweile.exe'",
                    "[{ts}] audit: hacker entered the chat",
                    "[{ts}] gpu0: rendering 4000 fps of pure chaos",
                    "[{ts}] fan{d}: spinning at {n} rpm (send help)"})};

    /** Fenster-Layout je Monitor (Anteile von x, y, Breite, Höhe) – absichtlich überlappend. */
    private static final double[][] LAYOUT = {
            {0.02, 0.04, 0.40, 0.42}, {0.35, 0.11, 0.33, 0.36}, {0.66, 0.03, 0.32, 0.50},
            {0.04, 0.50, 0.37, 0.46}, {0.43, 0.53, 0.30, 0.42}, {0.69, 0.57, 0.29, 0.39}};

    private static final String[] SVC = {"ssh", "http", "https", "minecraft", "toaster", "fritzbox", "kaffee", "rdp"};
    private static final Pattern TOKEN = Pattern.compile("\\{(\\w+)}");

    /**
     * Ein Monitor = ein eigenes JWindow. (Ein einziges Fenster über Monitore mit unterschiedlicher
     * Windows-Skalierung wird von Java falsch positioniert/skaliert.)
     */
    private static final class Screen {
        final JWindow window;
        final boolean primary;
        final List<Term> terms = new ArrayList<>();
        final Font termFont, termTitleFont, tagFont;

        Screen(JWindow window, boolean primary, Font termFont, Font termTitleFont, Font tagFont) {
            this.window = window;
            this.primary = primary;
            this.termFont = termFont;
            this.termTitleFont = termTitleFont;
            this.tagFont = tagFont;
        }
    }

    private final List<Screen> screens = new ArrayList<>();
    private Timer anim;
    private Timer closer;
    private final List<Msg> msgs = new ArrayList<>();
    private Font msgFont, msgTitleFont, msgKanaFont, msgTagFont;

    /** Zeigt den Fake-Hack für 'seconds' Sekunden. 'msg' optional (eigenes Nachrichtenfenster).
     *  Backdrop mit allen Terminal-Fenstern (für Nachrichten). */
    public synchronized void show(int seconds, String msg) {
        show(seconds, LAYOUT.length, msg);
    }

    /** Wie {@link #show(int, String)}, aber mit wählbarer Anzahl Terminal-Fenster (1..LAYOUT.length).
     *  Die Anzahl greift nur, wenn das Overlay neu geöffnet wird – ein zweiter Klick stapelt nichts. */
    public synchronized void show(int seconds, int count, String msg) {
        final int n = Math.max(1, Math.min(LAYOUT.length, count));
        final String m = (msg == null || msg.isBlank()) ? null
                : msg.strip().substring(0, Math.min(msg.strip().length(), 280));
        Runnable r = () -> {
            if (screens.isEmpty()) open(n);
            if (m != null) {
                msgs.add(new Msg(m, System.nanoTime()));
                while (msgs.size() > MAX_MESSAGES) msgs.remove(0);
            }
            restartCloser(seconds); // läuft schon: nur auffrischen
        };
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else SwingUtilities.invokeLater(r);
    }

    private void open(int count) {
        var ge = GraphicsEnvironment.getLocalGraphicsEnvironment();
        GraphicsDevice primaryDev = ge.getDefaultScreenDevice();
        boolean consolas = Arrays.asList(ge.getAvailableFontFamilyNames()).contains("Consolas");
        String mono = consolas ? "Consolas" : Font.MONOSPACED;
        int ph = Math.max(600, primaryDev.getDefaultConfiguration().getBounds().height);
        msgFont = new Font(mono, Font.BOLD, Math.max(26, ph / 28));
        msgTitleFont = new Font(mono, Font.BOLD, Math.max(16, ph / 48));
        Font kana = new Font(Font.DIALOG, Font.BOLD, Math.max(14, ph / 60)); // Dialog hat Japanisch-Fallback
        msgKanaFont = kana.canDisplayUpTo("メッセージ受信") == -1 ? kana : null;
        msgTagFont = new Font(mono, Font.BOLD, Math.max(11, ph / 90));

        msgs.clear();
        var rnd = ThreadLocalRandom.current();
        long now = System.nanoTime();
        int k = 0;
        GraphicsDevice[] devs = ge.getScreenDevices();
        boolean hasPrimary = Arrays.asList(devs).contains(primaryDev);
        for (GraphicsDevice d : devs) {
            Rectangle b = d.getDefaultConfiguration().getBounds();
            int sh = Math.max(600, b.height);
            JWindow w = new JWindow(d.getDefaultConfiguration());
            Screen s = new Screen(w, hasPrimary ? d.equals(primaryDev) : d == devs[0],
                    new Font(mono, Font.PLAIN, Math.max(12, sh / 72)),
                    new Font(mono, Font.BOLD, Math.max(11, sh / 80)),
                    new Font(mono, Font.BOLD, Math.max(9, sh / 110)));

            // Terminals auf diesem Monitor verteilen (lokale Koordinaten), leicht zufällig verschoben.
            // Nur die gewählte Anzahl 'count' Fenster – die LAYOUT-Größen bleiben unverändert.
            for (int li = 0; li < count; li++) {
                double[] l = LAYOUT[li];
                double jx = (rnd.nextDouble() - 0.5) * 0.03, jy = (rnd.nextDouble() - 0.5) * 0.03;
                Rectangle r = new Rectangle(
                        (int) (b.width * Math.max(0.005, l[0] + jx)), (int) (b.height * Math.max(0.005, l[1] + jy)),
                        (int) (b.width * l[2]), (int) (b.height * l[3]));
                Kind kind = KINDS[k++ % KINDS.length];
                Term t = new Term(r, kind, (long) (kind.baseMs() * (0.7 + rnd.nextDouble() * 0.7)) * MS,
                        String.format("PID_%04X", rnd.nextInt(0x10000)));
                t.next = now + rnd.nextLong(t.intervalNs);
                t.appear = now + rnd.nextLong(1200 * MS); // Fenster ploppen nacheinander auf
                for (int i = 0; i < 40; i++) t.lines.addLast(fill(kind.pool()[rnd.nextInt(kind.pool().length)]
                        .replaceFirst("^PROG:", "")));
                s.terms.add(t);
            }
            k += 2; // nächster Monitor startet mit anderen Fenstertypen

            w.setAlwaysOnTop(true);
            w.setFocusableWindowState(false);
            w.setBounds(b);
            HackPanel p = new HackPanel(s);
            if (d.isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT)) {
                w.setBackground(new Color(0, 0, 0, 0)); // transparent: nur die Fenster sind sichtbar
                p.setOpaque(false);
            } else {
                p.setOpaque(true);
                p.setBackground(Color.BLACK);
            }
            w.setContentPane(p);
            w.setVisible(true);
            screens.add(s);
        }
        anim = new Timer(50, e -> tick()); // ~20 Bilder/s
        anim.start();
    }

    private void restartCloser(int seconds) {
        if (closer != null) closer.stop();
        closer = new Timer(Math.max(1, Math.min(120, seconds)) * 1000, e -> close());
        closer.setRepeats(false);
        closer.start();
    }

    /** Beendet das Overlay sofort. */
    public synchronized void close() {
        Runnable r = () -> {
            if (anim != null) { anim.stop(); anim = null; }
            if (closer != null) { closer.stop(); closer = null; }
            for (Screen s : screens) s.window.dispose();
            screens.clear();
            msgs.clear();
        };
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else SwingUtilities.invokeLater(r);
    }

    private void tick() {
        if (screens.isEmpty()) return;
        long now = System.nanoTime();
        var rnd = ThreadLocalRandom.current();
        for (Screen s : screens) {
            for (Term t : s.terms) {
                stepTerm(t, now);
                if (now > t.glitchUntil && rnd.nextInt(400) == 0) t.glitchUntil = now + rnd.nextLong(60, 180) * MS;
            }
            s.window.getContentPane().repaint();
        }
    }

    private void stepTerm(Term t, long now) {
        if (now < t.next) return;
        var rnd = ThreadLocalRandom.current();
        t.next = now + (long) (t.intervalNs * (0.5 + rnd.nextDouble()));
        if (t.prog >= 0) { // laufender Fortschrittsbalken: letzte Zeile aktualisieren
            t.prog = Math.min(100, t.prog + rnd.nextInt(3, 15));
            t.lines.pollLast();
            t.lines.addLast(progLine(t.progLabel, t.prog));
            if (t.prog >= 100) { t.prog = -1; t.lines.addLast("    ... done."); }
        } else {
            String tpl = t.kind.pool()[rnd.nextInt(t.kind.pool().length)];
            if (tpl.startsWith("PROG:")) {
                t.progLabel = fill(tpl.substring(5));
                t.prog = 0;
                t.lines.addLast(progLine(t.progLabel, 0));
            } else {
                t.lines.addLast(fill(tpl));
            }
        }
        while (t.lines.size() > 80) t.lines.removeFirst();
    }

    private static String progLine(String label, int p) {
        int f = p / 5;
        return label + " [" + "#".repeat(f) + ".".repeat(20 - f) + "] " + p + "%";
    }

    /** Ersetzt Platzhalter wie {ip}, {hex}, {n} durch Zufallswerte. */
    private static String fill(String tpl) {
        var rnd = ThreadLocalRandom.current();
        Matcher m = TOKEN.matcher(tpl);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String v = switch (m.group(1)) {
                case "ip" -> rnd.nextInt(10, 223) + "." + rnd.nextInt(256) + "." + rnd.nextInt(256) + "." + rnd.nextInt(1, 255);
                case "port" -> String.valueOf(new int[]{22, 80, 443, 1337, 25565, 8080, 3389, 9001}[rnd.nextInt(8)]);
                case "svc" -> SVC[rnd.nextInt(SVC.length)];
                case "n" -> String.valueOf(rnd.nextInt(100, 99999));
                case "d" -> String.valueOf(rnd.nextInt(1, 9));
                case "pct" -> String.valueOf(rnd.nextInt(1, 100));
                case "hex" -> String.format("%08X", rnd.nextInt() & 0x7FFFFFFF);
                case "addr" -> String.format("%08x", rnd.nextInt(0x10000) * 16);
                case "hx" -> String.format("%08x", rnd.nextInt() & 0x7FFFFFFF);
                case "asc" -> randomAscii(16);
                case "mac" -> String.format("%02X:%02X:%02X:%02X:%02X:%02X", rnd.nextInt(256), rnd.nextInt(256),
                        rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256));
                case "ts" -> String.format("%6d.%06d", rnd.nextInt(1000, 99999), rnd.nextInt(1000000));
                default -> m.group();
            };
            m.appendReplacement(sb, Matcher.quoteReplacement(v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String randomAscii(int n) {
        var rnd = ThreadLocalRandom.current();
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) sb.append(rnd.nextInt(4) == 0 ? '.' : (char) rnd.nextInt(33, 127));
        return sb.toString();
    }

    /** Rechteck mit abgeschrägter Ecke oben links und unten rechts. */
    private static Path2D chamfer(float x, float y, float w, float h, float c) {
        Path2D p = new Path2D.Float();
        p.moveTo(x + c, y);
        p.lineTo(x + w, y);
        p.lineTo(x + w, y + h - c);
        p.lineTo(x + w - c, y + h);
        p.lineTo(x, y + h);
        p.lineTo(x, y + c);
        p.closePath();
        return p;
    }

    private static Color alpha(Color c, int a) {
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), Math.max(0, Math.min(255, a)));
    }

    private static final class Term {
        final Rectangle r;
        final Kind kind;
        final long intervalNs;
        final String tag;
        final ArrayDeque<String> lines = new ArrayDeque<>();
        long next, appear, glitchUntil;
        int prog = -1;
        String progLabel;

        Term(Rectangle r, Kind kind, long intervalNs, String tag) {
            this.r = r; this.kind = kind; this.intervalNs = intervalNs; this.tag = tag;
        }
    }

    private record Msg(String text, long start) { }

    private final class HackPanel extends JPanel {
        private final Screen s;
        private Rectangle area; // Fläche dieses Monitors (lokal) für die Nachrichten

        HackPanel(Screen s) { this.s = s; setDoubleBuffered(true); }

        @Override protected void paintComponent(Graphics g0) {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0;
            area = new Rectangle(0, 0, getWidth(), getHeight());
            if (!isOpaque()) { // transparenten Puffer jedes Bild leeren, sonst stapeln sich halbtransparente Pixel
                Composite old = g.getComposite();
                g.setComposite(AlphaComposite.Clear);
                g.fillRect(0, 0, area.width, area.height);
                g.setComposite(old);
            }
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            long now = System.nanoTime();
            boolean blink = (now / 450_000_000L) % 2 == 0;
            for (Term t : s.terms) drawTerm(g, t, now, blink);
            if (s.primary && !msgs.isEmpty()) drawMessages(g, now, blink);
        }

        /** Drei kleine schräge Balken (rot/gelb/cyan) als "Fensterknöpfe". */
        private void drawButtons(Graphics2D g, int x, int cy, int size) {
            Color[] c = {RED, YELLOW, CYAN};
            for (int i = 0; i < 3; i++) {
                int bx = x + i * (size + 5);
                Polygon p = new Polygon(new int[]{bx + 3, bx + size + 3, bx + size, bx},
                        new int[]{cy - size / 2, cy - size / 2, cy + size / 2, cy + size / 2}, 4);
                g.setColor(Color.BLACK);
                g.fillPolygon(p);
                g.setColor(c[i]);
                g.fill(new Polygon(new int[]{bx + 4, bx + size + 2, bx + size - 1, bx + 1},
                        new int[]{cy - size / 2 + 1, cy - size / 2 + 1, cy + size / 2 - 1, cy + size / 2 - 1}, 4));
            }
        }

        /** Gelb-schwarze Warnstreifen in einem Rechteck. */
        private void drawHazard(Graphics2D g0, int x, int y, int w, int h, Color c) {
            Graphics2D g = (Graphics2D) g0.create();
            g.clipRect(x, y, w, h);
            g.setColor(c);
            g.fillRect(x, y, w, h);
            g.setColor(Color.BLACK);
            for (int i = -h; i < w; i += h) {
                g.fillPolygon(new int[]{x + i, x + i + h / 2, x + i + h / 2 + h, x + i + h},
                        new int[]{y + h, y + h, y, y}, 4);
            }
            g.dispose();
        }

        private void drawTerm(Graphics2D g0, Term t, long now, boolean blink) {
            if (now < t.appear) return;
            long age = now - t.appear;
            var rnd = ThreadLocalRandom.current();
            boolean booting = age < 320 * MS;
            boolean glitch = booting || now < t.glitchUntil;
            if (booting && (age / (50 * MS)) % 2 == 1) return; // Flackern beim Aufpoppen

            Rectangle r = t.r;
            Color acc = t.kind.accent();
            int cut = Math.max(12, r.height / 22);
            int dx = glitch ? rnd.nextInt(-10, 11) : 0;
            Graphics2D g = (Graphics2D) g0.create();
            g.translate(dx, 0);
            Path2D shape = chamfer(r.x, r.y, r.width, r.height, cut);

            if (glitch) { // RGB-Split: versetzte Geister-Umrisse
                g.setStroke(new BasicStroke(2f));
                g.setColor(alpha(CYAN, 170));
                g.draw(chamfer(r.x - 6, r.y + 2, r.width, r.height, cut));
                g.setColor(alpha(PINK, 170));
                g.draw(chamfer(r.x + 6, r.y - 2, r.width, r.height, cut));
            }
            g.setColor(new Color(0, 0, 0, 110)); // Schatten
            g.fill(chamfer(r.x + 7, r.y + 9, r.width, r.height, cut));
            g.setColor(TERM_BG);
            g.fill(shape);

            Graphics2D c = (Graphics2D) g.create();
            c.clip(shape);
            // Titelleiste in Akzentfarbe, schwarze Schrift
            c.setFont(s.termTitleFont);
            FontMetrics tfm = c.getFontMetrics();
            int barH = tfm.getHeight() + 10;
            c.setColor(acc);
            c.fillRect(r.x, r.y, r.width, barH);
            int bs = Math.max(8, barH / 2);
            drawButtons(c, r.x + cut + 6, r.y + barH / 2, bs);
            int tx = r.x + cut + 6 + 3 * (bs + 5) + 10;
            c.setColor(Color.BLACK);
            int baseY = r.y + (barH + tfm.getAscent() - tfm.getDescent()) / 2;
            c.drawString(t.kind.title(), tx, baseY);
            int hzW = Math.min(70, r.width / 6);
            drawHazard(c, r.x + r.width - hzW - 4, r.y + 4, hzW, barH - 8, acc);
            c.setFont(s.tagFont);
            FontMetrics gfm = c.getFontMetrics();
            c.setColor(Color.BLACK);
            c.drawString(t.tag, r.x + r.width - hzW - 12 - gfm.stringWidth(t.tag), baseY);
            // feine Scanlines im Fenster
            c.setColor(new Color(255, 255, 255, 8));
            for (int y = r.y + barH; y < r.y + r.height; y += 3) c.fillRect(r.x, y, r.width, 1);

            c.setFont(s.termFont);
            FontMetrics fm = c.getFontMetrics();
            int lh = fm.getHeight(), pad = 12;
            int x = r.x + pad;
            int y = r.y + r.height - pad - fm.getDescent(); // unterste Zeile: Prompt + Cursor
            c.setColor(Color.WHITE);
            c.drawString(t.kind.prompt(), x, y);
            if (blink) {
                c.setColor(acc);
                c.fillRect(x + fm.stringWidth(t.kind.prompt()) + 2, y - fm.getAscent() + 2, fm.charWidth('M'), fm.getAscent());
            }
            int top = r.y + barH + lh;
            Iterator<String> it = t.lines.descendingIterator();
            y -= lh;
            int sliceY = glitch ? r.y + barH + rnd.nextInt(Math.max(1, r.height - barH)) : -1;
            while (it.hasNext() && y >= top - lh / 2) {
                String line = it.next();
                int off = (glitch && Math.abs(y - sliceY) < lh * 2) ? rnd.nextInt(-24, 25) : 0;
                c.setColor(lineColor(line));
                c.drawString(line, x + off, y);
                y -= lh;
            }
            c.dispose();

            // Rahmen + Eckklammern
            g.setStroke(new BasicStroke(1.5f));
            g.setColor(alpha(acc, 150));
            g.draw(shape);
            g.setStroke(new BasicStroke(3f));
            g.setColor(acc);
            int L = Math.max(16, r.width / 18);
            g.drawPolyline(new int[]{r.x - 4, r.x - 4, r.x - 4 + L}, new int[]{r.y + r.height - L, r.y + r.height + 4, r.y + r.height + 4}, 3);
            g.drawPolyline(new int[]{r.x + r.width - L, r.x + r.width + 4, r.x + r.width + 4}, new int[]{r.y - 4, r.y - 4, r.y - 4 + L}, 3);
            g.dispose();
        }

        private Color lineColor(String line) {
            if (line.startsWith("$") || line.startsWith("C:\\")) return Color.WHITE;
            if (line.contains("[!]") || line.contains("DENIED")) return PINK;
            if (line.contains("[+]") || line.contains("GRANTED") || line.contains("ERFOLGREICH")) return YELLOW;
            return TEXT;
        }

        /** Nachrichtenfenster mittig untereinander stapeln (leicht versetzt); passt es nicht, überlappend kaskadieren. */
        private void drawMessages(Graphics2D g, long now, boolean blink) {
            int n = msgs.size(), gap = 26;
            int[] hs = new int[n];
            int total = gap * (n - 1);
            for (int i = 0; i < n; i++) { hs[i] = boxHeight(g, msgs.get(i)); total += hs[i]; }
            int boxW = boxWidth();
            int shift = Math.max(24, msgFont.getSize());
            boolean fits = total <= area.height - 40;
            int y = area.y + (area.height - (fits ? total : hs[n - 1])) / 2;
            int step = Math.max(36, msgFont.getSize() + 10);
            for (int i = 0; i < n; i++) {
                double off = i - (n - 1) / 2.0;
                int bx = area.x + (area.width - boxW) / 2 + (int) (off * shift);
                int by = fits ? y : area.y + (area.height - hs[i]) / 2 + (int) (off * step);
                bx = Math.max(area.x + 16, Math.min(bx, area.x + area.width - boxW - 16));
                by = Math.max(area.y + 16, Math.min(by, area.y + area.height - hs[i] - 16));
                drawMessage(g, msgs.get(i), bx, by, now, blink);
                y += hs[i] + gap;
            }
        }

        private int boxWidth() {
            return Math.max(480, Math.min(area.width - 160, Math.min(1400, (int) (area.width * 0.62))));
        }

        private int pad() { return Math.max(24, msgFont.getSize() * 3 / 4); }

        private int barHeight(Graphics2D g) { return g.getFontMetrics(msgTitleFont).getHeight() + 22; }

        private int boxHeight(Graphics2D g, Msg msg) {
            FontMetrics fm = g.getFontMetrics(msgFont);
            int lines = wrap(msg.text(), fm, boxWidth() - 2 * pad()).size();
            return barHeight(g) + pad() * 2 + lines * fm.getHeight();
        }

        private void drawMessage(Graphics2D g0, Msg msg, int bx, int by, long now, boolean blink) {
            Graphics2D g = (Graphics2D) g0.create();
            var rnd = ThreadLocalRandom.current();
            FontMetrics fm = g.getFontMetrics(msgFont);
            int pad = pad(), boxW = boxWidth();
            List<String> lines = wrap(msg.text(), fm, boxW - 2 * pad);
            FontMetrics tfm = g.getFontMetrics(msgTitleFont);
            int barH = barHeight(g);
            int lh = fm.getHeight();
            int boxH = barH + pad * 2 + lines.size() * lh;
            int cut = Math.max(20, barH * 2 / 3);

            long age = now - msg.start();
            boolean glitch = age < 420 * MS;
            if (glitch) g.translate(rnd.nextInt(-14, 15), 0);
            Path2D shape = chamfer(bx, by, boxW, boxH, cut);

            if (glitch) {
                g.setStroke(new BasicStroke(3f));
                g.setColor(alpha(CYAN, 200));
                g.draw(chamfer(bx - 10, by + 3, boxW, boxH, cut));
                g.setColor(alpha(RED, 200));
                g.draw(chamfer(bx + 10, by - 3, boxW, boxH, cut));
            }
            // Neon-Glow (pink) + dicker gelber Rahmen
            float pulse = 0.75f + 0.25f * (float) Math.sin(age / 180_000_000.0);
            for (int i = 4; i >= 1; i--) {
                g.setStroke(new BasicStroke(4 + i * 6));
                g.setColor(alpha(PINK, (int) (24 * pulse * (5 - i))));
                g.draw(shape);
            }
            g.setColor(MSG_BG);
            g.fill(shape);

            Graphics2D c = (Graphics2D) g.create();
            c.clip(shape);
            c.setColor(MSG_BAR);
            c.fillRect(bx, by, boxW, barH);
            // roter Titel-Tab, schräg abgeschnitten
            String title = "EINGEHENDE NACHRICHT";
            int tabW = cut + 24 + tfm.stringWidth(title) + 34;
            c.setColor(RED);
            c.fillPolygon(new int[]{bx, bx + tabW, bx + tabW - barH / 2, bx}, new int[]{by, by, by + barH, by + barH}, 4);
            c.setFont(msgTitleFont);
            c.setColor(Color.WHITE);
            int ty = by + (barH + tfm.getAscent() - tfm.getDescent()) / 2;
            c.drawString(title, bx + cut + 14, ty);
            if (msgKanaFont != null) {
                c.setFont(msgKanaFont);
                c.setColor(YELLOW);
                c.drawString("// メッセージ受信", bx + tabW + 14, ty);
            }
            int hzW = Math.min(140, boxW / 7);
            drawHazard(c, bx + boxW - hzW - 16, by + barH / 4, hzW, barH / 2, YELLOW);
            c.setColor(YELLOW);
            c.fillRect(bx, by + barH - 3, boxW, 3);
            c.setColor(new Color(255, 255, 255, 7)); // Scanlines
            for (int y = by + barH; y < by + boxH; y += 3) c.fillRect(bx, y, boxW, 1);
            c.setFont(msgTagFont);
            c.setColor(alpha(CYAN, 170));
            String tag = "SRC: ZUSCHAUER // PRIO: MAX";
            FontMetrics gfm = c.getFontMetrics();
            c.drawString(tag, bx + boxW - cut - 12 - gfm.stringWidth(tag), by + boxH - gfm.getDescent() - 8);
            c.dispose();

            g.setStroke(new BasicStroke(1.5f)); // innere Cyan-Linie
            g.setColor(alpha(CYAN, 110));
            g.draw(chamfer(bx + 7, by + barH + 6, boxW - 14, boxH - barH - 13, cut - 6));
            g.setStroke(new BasicStroke(4f));
            g.setColor(age < 350 * MS && (age / (60 * MS)) % 2 == 0 ? Color.WHITE : YELLOW);
            g.draw(shape);

            // Text per Schreibmaschine eintippen (Layout steht fest, nur die Zeichen kommen nach und nach)
            int remaining = (int) Math.min(Integer.MAX_VALUE, age / TYPE_NS_PER_CHAR);
            g.setFont(msgFont);
            int y = by + barH + pad + fm.getAscent();
            int cx = bx + pad, cy = y;
            boolean typing = false;
            for (String line : lines) {
                if (remaining <= 0) break;
                String vis = remaining >= line.length() ? line : line.substring(0, remaining);
                typing = remaining < line.length();
                remaining -= line.length();
                int off = glitch && rnd.nextInt(3) == 0 ? rnd.nextInt(-18, 19) : 0;
                g.setColor(Color.WHITE);
                g.drawString(vis, bx + pad + off, y);
                cx = bx + pad + fm.stringWidth(vis);
                cy = y;
                if (typing) break;
                y += lh;
            }
            if (age / TYPE_NS_PER_CHAR == 0) { cx = bx + pad; cy = y; }
            if (typing || blink) {
                g.setColor(CYAN);
                g.fillRect(cx + 4, cy - fm.getAscent() + 4, Math.max(8, fm.charWidth('M') / 2), fm.getAscent() - 2);
            }
            g.dispose();
        }

        /** Zeilenumbruch nach Wörtern; überlange Wörter werden hart getrennt. */
        private List<String> wrap(String text, FontMetrics fm, int maxW) {
            List<String> out = new ArrayList<>();
            for (String para : text.split("\n")) {
                StringBuilder cur = new StringBuilder();
                for (String word : para.split(" ")) {
                    while (fm.stringWidth(word) > maxW && word.length() > 1) {
                        if (!cur.isEmpty()) { out.add(cur.toString()); cur.setLength(0); }
                        int n = word.length();
                        while (n > 1 && fm.stringWidth(word.substring(0, n)) > maxW) n--;
                        out.add(word.substring(0, n));
                        word = word.substring(n);
                    }
                    String test = cur.isEmpty() ? word : cur + " " + word;
                    if (fm.stringWidth(test) > maxW && !cur.isEmpty()) { out.add(cur.toString()); cur = new StringBuilder(word); }
                    else cur = new StringBuilder(test);
                }
                out.add(cur.toString());
            }
            return out;
        }
    }
}
