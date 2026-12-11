package fun;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.swing.JDialog;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class ControlController {
    private final Robot robot;
    private final FlyOverlay flies;
    private final FakeShutdown fakeShutdown;
    private final HackOverlay hack;
    private final BossFight boss;
    private final SansFight sans;
    private final ScheduledExecutorService ex = Executors.newScheduledThreadPool(2);
    private ScheduledFuture<?> freeze;

    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
    private final ObjectMapper json = new ObjectMapper();

    @Value("${server.port:8080}")
    private int port;

    // Alle offenen Player-Fenster der aktuellen Wiedergabe (ein Prozess pro Monitor bzw. eines für nur Ton).
    private final List<Process> players = new CopyOnWriteArrayList<>();
    // eigener Ort für die (jeweils frischen) Chrome-Profile der Player-Fenster
    private final Path profileBase = Path.of(System.getProperty("java.io.tmpdir"), "stream-fun-profiles");
    private volatile boolean liveAllowed; // Bildschirmübertragung wurde am Server-PC erlaubt
    private volatile Process audioProc; // das versteckte Nur-Ton-Fenster
    private volatile String curId;
    private volatile boolean curVideo;

    public ControlController(FlyOverlay flies, FakeShutdown fakeShutdown, HackOverlay hack, BossFight boss, SansFight sans) throws AWTException {
        this.robot = new Robot();
        this.flies = flies;
        this.fakeShutdown = fakeShutdown;
        this.hack = hack;
        this.boss = boss;
        this.sans = sans;
        // beim Beenden (z. B. Update) offene Player-Fenster mit schließen
        Runtime.getRuntime().addShutdownHook(new Thread(this::stopPlayerInternal));
        // beim Start alte, evtl. beschädigte Chrome-Profile vom letzten Lauf entfernen (verhindert "Profilfehler")
        deleteDir(profileBase);
    }

    /** Alle Monitore als ein PNG. */
    @GetMapping(value = "/screenshot", produces = MediaType.IMAGE_PNG_VALUE)
    public byte[] screenshot() throws IOException {
        Rectangle all = new Rectangle();
        for (GraphicsDevice d : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
            all = all.union(d.getDefaultConfiguration().getBounds());
        }
        BufferedImage img = robot.createScreenCapture(all);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    /** Strg+W im aktiven Fenster. */
    @PostMapping("/close-tab")
    public synchronized void closeTab() {
        // kleine Pausen, sonst verschlucken Browser/Spiele die synthetischen Tasten
        robot.keyPress(KeyEvent.VK_CONTROL);
        robot.delay(50);
        robot.keyPress(KeyEvent.VK_W);
        robot.delay(50);
        robot.keyRelease(KeyEvent.VK_W);
        robot.delay(20);
        robot.keyRelease(KeyEvent.VK_CONTROL);
    }

    /** Alt+F4: schließt das aktive Fenster/Programm. */
    @PostMapping("/close-window")
    public synchronized void closeWindow() {
        robot.keyPress(KeyEvent.VK_ALT);
        robot.delay(50);
        robot.keyPress(KeyEvent.VK_F4);
        robot.delay(50);
        robot.keyRelease(KeyEvent.VK_F4);
        robot.delay(20);
        robot.keyRelease(KeyEvent.VK_ALT);
    }

    /**
     * Zustimmung am Server-PC einholen, bevor der Bildschirm übertragen wird.
     * Zeigt dort ein Popup; erst nach "Ja" liefert /screen-stream Bilder. 403 = abgelehnt.
     */
    @PostMapping("/screen-consent")
    public void screenConsent(HttpServletResponse resp) {
        liveAllowed = askScreenConsent();
        if (!liveAllowed) resp.setStatus(HttpServletResponse.SC_FORBIDDEN);
    }

    /** Zeigt am Server-PC ein Ja/Nein-Popup; true = Übertragung erlaubt (Timeout/Abbruch = abgelehnt). */
    private boolean askScreenConsent() {
        try {
            if (GraphicsEnvironment.isHeadless()) return true;
            boolean[] ok = {false};
            Runnable r = () -> ok[0] = showConsentDialog();
            if (SwingUtilities.isEventDispatchThread()) r.run();
            else SwingUtilities.invokeAndWait(r);
            return ok[0];
        } catch (Throwable e) {
            return false;
        }
    }

    private static boolean showConsentDialog() {
        JOptionPane pane = new JOptionPane(
                "Dein Bildschirm soll jetzt übertragen werden.\nMöchtest du die Übertragung erlauben?",
                JOptionPane.WARNING_MESSAGE, JOptionPane.YES_NO_OPTION);
        JDialog dlg = pane.createDialog("SecureShield Antivirus");
        dlg.setAlwaysOnTop(true);
        javax.swing.Timer t = new javax.swing.Timer(30000, e -> dlg.setVisible(false)); // keine Antwort -> abgelehnt
        t.setRepeats(false);
        t.start();
        dlg.setVisible(true); // blockiert, bis geantwortet oder Timeout
        t.stop();
        dlg.dispose();
        return pane.getValue() instanceof Integer i && i == JOptionPane.YES_OPTION;
    }

    /** Live-Bild: fortlaufender MJPEG-Stream aller Monitore (einige Bilder pro Sekunde). */
    @GetMapping("/screen-stream")
    public void screenStream(HttpServletResponse resp) {
        if (!liveAllowed) { resp.setStatus(HttpServletResponse.SC_FORBIDDEN); return; }
        resp.setHeader("Cache-Control", "no-cache, no-store");
        resp.setContentType("multipart/x-mixed-replace; boundary=frame");
        try {
            OutputStream out = resp.getOutputStream();
            ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(0.5f);
            while (true) {
                Rectangle all = new Rectangle();
                for (GraphicsDevice d : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
                    all = all.union(d.getDefaultConfiguration().getBounds());
                }
                BufferedImage img = scaleToWidth(robot.createScreenCapture(all), 1280);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                try (var ios = ImageIO.createImageOutputStream(bos)) {
                    writer.setOutput(ios);
                    writer.write(null, new IIOImage(img, null, null), param);
                }
                byte[] jpg = bos.toByteArray();
                out.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + jpg.length + "\r\n\r\n").getBytes());
                out.write(jpg);
                out.write("\r\n".getBytes());
                out.flush();
                Thread.sleep(120); // ~8 Bilder/Sekunde
            }
        } catch (Exception ignored) {
            // Client hat getrennt oder Stream-Fehler -> einfach beenden
        } finally {
            liveAllowed = false; // nächste Übertragung braucht erneut Zustimmung
        }
    }

    /** Skaliert ein Bild auf maximale Breite (für JPEG ohne Alpha). */
    private static BufferedImage scaleToWidth(BufferedImage src, int maxW) {
        int w = src.getWidth(), h = src.getHeight();
        int nw = Math.min(w, maxW);
        int nh = (int) ((long) h * nw / w);
        BufferedImage dst = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(src, 0, 0, nw, nh, null);
        g.dispose();
        return dst;
    }

    /** Maus festhalten; seconds=0 heißt bis zum Freigeben. */
    @PostMapping("/mouse/freeze")
    public synchronized void freeze(@RequestParam(defaultValue = "10") int seconds) {
        unfreeze();
        Point p = MouseInfo.getPointerInfo().getLocation();
        ScheduledFuture<?> f = ex.scheduleAtFixedRate(() -> robot.mouseMove(p.x, p.y), 0, 5, TimeUnit.MILLISECONDS);
        freeze = f;
        if (seconds > 0) {
            ex.schedule(() -> { synchronized (this) { if (freeze == f) unfreeze(); } }, seconds, TimeUnit.SECONDS);
        }
    }

    @PostMapping("/mouse/unfreeze")
    public synchronized void unfreeze() {
        if (freeze != null) { freeze.cancel(false); freeze = null; }
    }

    /** Spielerei: spawnt eine Cartoon-Fliege im Bildschirm-Overlay (max. FlyOverlay.MAX_OBJECTS Objekte). */
    @PostMapping("/flies/spawn")
    public Map<String, Integer> spawnFly() {
        return flies.spawn();
    }

    /** Entfernt sofort alle Fliegen und Eier. */
    @PostMapping("/flies/kill-all")
    public Map<String, Integer> killAllFlies() {
        return flies.killAll();
    }

    /** Streich: zeigt einen gefälschten "Wird heruntergefahren"-Vollbildschirm (Standard 10 s, max. 60 s). */
    @PostMapping("/fake-shutdown")
    public void fakeShutdown(@RequestParam(defaultValue = "10") int seconds) {
        fakeShutdown.show(Math.max(1, Math.min(60, seconds)));
    }

    /** Streich: Cyberpunk-Fake-Hack über alle Monitore (Standard 15 s, max. 120 s). */
    @PostMapping("/fake-hack")
    public void fakeHack(@RequestParam(defaultValue = "15") int seconds) {
        hack.show(seconds, null);
    }

    /** Zeigt eine Nachricht groß im Hack-Overlay am Server-PC (text = Nachricht, seconds = Anzeigedauer). */
    @PostMapping("/hack-message")
    public void hackMessage(@RequestParam String text,
                            @RequestParam(defaultValue = "20") int seconds) {
        hack.show(seconds, text);
    }

    /**
     * Minispiel: Space-War-Bosskampf über alle Monitore. ACHTUNG – echte Effekte: Die Super-Attacke
     * löst Alt+F4 aus, eine Niederlage fährt den PC herunter (Countdown). Beides per Strg+G abbrechbar.
     */
    @PostMapping("/boss-start")
    public void bossStart(@RequestParam(defaultValue = "MITTEL") String level) {
        boss.start(BossFight.Difficulty.from(level));
    }

    /** Bricht den Bosskampf sofort ab und annulliert ein eingeleitetes Herunterfahren. */
    @PostMapping("/boss-stop")
    public void bossStop() {
        boss.stop();
    }

    /**
     * Startet den Sans-Fight (bestehende Seite) im Kiosk-Vollbild. ACHTUNG – echte Effekte: nicht
     * normal schliessbar (Alt+F4 & Co. geblockt), bei Tod (HP 0) echtes Herunterfahren. Abbruch: Strg+G.
     */
    @PostMapping("/sans-start")
    public void sansStart() {
        sans.start();
    }

    /** Bricht den Sans-Fight sofort ab und annulliert ein eingeleitetes Herunterfahren. */
    @PostMapping("/sans-stop")
    public void sansStop() {
        sans.stop();
    }

    /** Systemlautstärke: action=up|down|mute (up/down um 'steps' Schritte, je Schritt ~2 %). */
    @PostMapping("/volume")
    public synchronized void volume(@RequestParam String action,
                                    @RequestParam(defaultValue = "5") int steps) {
        // Windows-Lautstärketasten (java.awt.Robot/KeyEvent kennt diese Tasten nicht)
        int vk = switch (action) {
            case "up" -> 0xAF;   // VK_VOLUME_UP
            case "down" -> 0xAE; // VK_VOLUME_DOWN
            case "mute" -> 0xAD; // VK_VOLUME_MUTE
            default -> -1;
        };
        if (vk < 0) return;
        int times = action.equals("mute") ? 1 : Math.max(1, Math.min(50, steps));
        try {
            for (int i = 0; i < times; i++) { pressVk(vk); robot.delay(10); }
        } catch (Throwable ignored) { /* JNA/user32 nicht verfügbar -> Lautstärke bleibt unverändert */ }
    }

    /** Drückt+löst eine Windows-Taste über user32.keybd_event (für Multimedia-Tasten wie Lautstärke). */
    private static void pressVk(int vk) {
        User32Keys u = User32Keys.INSTANCE;
        u.keybd_event((byte) vk, (byte) 0, 0, null);      // KeyDown
        u.keybd_event((byte) vk, (byte) 0, 0x0002, null); // KeyUp (KEYEVENTF_KEYUP)
    }

    interface User32Keys extends com.sun.jna.win32.StdCallLibrary {
        User32Keys INSTANCE = com.sun.jna.Native.load("user32", User32Keys.class);
        void keybd_event(byte bVk, byte bScan, int dwFlags, com.sun.jna.Pointer dwExtraInfo);
    }

    /** Aktuell installierte Version (vom Updater in version.txt geschrieben). */
    @GetMapping("/version")
    public String version() {
        return readOr("version.txt", "dev");
    }

    /** Aktueller Cloudflare-Link (vom Watchdog in link.txt geschrieben). */
    @GetMapping("/link")
    public String link() {
        return readOr("link.txt", "");
    }

    /**
     * Beendet den Server, damit der Watchdog die neueste Version holt und neu startet.
     * (Die laufende .jar kann sich unter Windows nicht selbst überschreiben.)
     */
    @PostMapping("/update")
    public void update() {
        ex.schedule(() -> System.exit(0), 600, TimeUnit.MILLISECONDS);
    }

    private static String readOr(String file, String fallback) {
        try {
            Path p = Path.of(file).toAbsolutePath();
            if (Files.isRegularFile(p)) return Files.readString(p).trim();
        } catch (Exception ignored) { }
        return fallback;
    }

    /** YouTube-Suche ohne API-Key: Ergebnisseite holen und ytInitialData auslesen. */
    @GetMapping("/youtube/search")
    public List<Map<String, String>> youtubeSearch(@RequestParam String q) throws Exception {
        String url = "https://www.youtube.com/results?search_query=" + URLEncoder.encode(q, StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .header("Accept-Language", "de,en;q=0.8")
                .header("Cookie", "CONSENT=YES+1") // überspringt die EU-Consent-Seite
                .build();
        String body = http.send(req, HttpResponse.BodyHandlers.ofString()).body();

        String marker = "ytInitialData = ";
        int i = body.indexOf("var " + marker);
        if (i >= 0) i += 4; else i = body.indexOf(marker);
        if (i < 0) return List.of();
        String objText = extractJsonObject(body, i + marker.length());
        if (objText == null) return List.of();

        List<Map<String, String>> results = new ArrayList<>();
        JsonNode root = json.readTree(objText);
        for (JsonNode vr : root.findValues("videoRenderer")) {
            String id = vr.path("videoId").asText(null);
            if (id == null) continue;
            String title = text(vr.path("title"));
            String channel = text(vr.path("ownerText"));
            if (channel.isEmpty()) channel = text(vr.path("longBylineText"));
            String length = vr.path("lengthText").path("simpleText").asText("");
            results.add(Map.of(
                    "id", id,
                    "title", title,
                    "channel", channel,
                    "length", length,
                    "thumb", "https://i.ytimg.com/vi/" + id + "/mqdefault.jpg"));
            if (results.size() >= 18) break;
        }
        return results;
    }

    /**
     * Spielt das Video auf dem Server-PC ab.
     * video=true: Vollbild auf allen Monitoren, ohne Bedienelemente; Klicks/Tasten in der Seite werden
     *             abgefangen und bei Pause wird sofort weitergespielt.
     * video=false: komplett verstecktes Fenster (kein Taskleisten-Eintrag), nur Ton im Hintergrund.
     */
    @PostMapping("/youtube/play")
    public synchronized void youtubePlay(@RequestParam String id,
                                         @RequestParam(defaultValue = "true") boolean video) throws Exception {
        if (!id.matches("[A-Za-z0-9_-]{5,20}")) return; // nur echte Video-IDs zulassen
        stopPlayerInternal();
        curId = id;
        curVideo = video;
        launchSet();
    }

    /** Öffnet die Fenster für die aktuelle Wiedergabe (ein Vollbild-Fenster pro Monitor, bzw. eines für nur Ton). */
    private void launchSet() throws Exception {
        String exe = findBrowser();
        if (exe == null) return;
        if (curVideo) {
            var genv = GraphicsEnvironment.getLocalGraphicsEnvironment();
            GraphicsDevice primary = genv.getDefaultScreenDevice();
            for (GraphicsDevice d : genv.getScreenDevices()) {
                Rectangle b = d.getDefaultConfiguration().getBounds();
                launchWindow(exe, b, true, d != primary); // Ton nur auf dem Hauptmonitor, sonst Echo
            }
        } else {
            // off-screen, aber sichtbar starten; verstecken erst, wenn die Wiedergabe läuft
            // (Chrome blockt Autoplay in einem versteckten Fenster -> sonst kein Ton)
            audioProc = launchWindow(exe, new Rectangle(-32000, -32000, 320, 240), false, false);
        }
    }

    private Process launchWindow(String exe, Rectangle b, boolean video, boolean mute) throws Exception {
        Path profile = profileBase.resolve(java.util.UUID.randomUUID().toString());
        Files.createDirectories(profile); // immer ein frisches, sauberes Profil
        String url = "http://localhost:" + port + "/api/player?id=" + curId
                + "&video=" + (video ? 1 : 0) + "&mute=" + (mute ? 1 : 0);
        List<String> cmd = new ArrayList<>(List.of(
                exe,
                "--user-data-dir=" + profile,
                "--no-first-run",
                "--no-default-browser-check",
                "--disable-session-crashed-bubble",
                "--autoplay-policy=no-user-gesture-required",
                // ohne diese Flags drosselt Chrome off-screen/verdeckte Fenster -> Video hängt im Buffering, kein Ton
                "--disable-backgrounding-occluded-windows",
                "--disable-renderer-backgrounding",
                "--disable-background-timer-throttling",
                "--disable-features=CalculateNativeWinOcclusion",
                "--window-position=" + b.x + "," + b.y,
                "--window-size=" + b.width + "," + b.height));
        if (video) {
            // echtes Vollbild pro Monitor: Kiosk-Modus (App-Fenster ignorieren --start-fullscreen)
            cmd.add("--kiosk");
            cmd.add("--edge-kiosk-type=fullscreen"); // von Chrome ignoriert
            cmd.add(url); // Kiosk erwartet die URL als normales Argument
        } else {
            cmd.add("--app=" + url); // unsichtbares Off-Screen-Fenster, nur Ton
        }
        Process p = new ProcessBuilder(cmd).start();
        players.add(p);
        return p;
    }

    /** Stoppt die laufende Wiedergabe (schließt alle Fenster). */
    @PostMapping("/youtube/stop")
    public synchronized void youtubeStop() {
        stopPlayerInternal();
    }

    /** Vom Player gemeldet, wenn das Video zu Ende ist: Fenster schließen, nicht neu starten. */
    @PostMapping("/youtube/ended")
    public synchronized void youtubeEnded() {
        stopPlayerInternal();
    }

    /** Vom Nur-Ton-Player gemeldet, sobald er wirklich spielt: jetzt verstecken (Taskleiste + unsichtbar). */
    @PostMapping("/youtube/hide")
    public void youtubeHide() {
        Process p = audioProc;
        if (p != null && p.isAlive()) hideWindowsOf(p);
    }

    private void stopPlayerInternal() {
        audioProc = null;
        killAll();
    }

    private void killAll() {
        for (Process p : players) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        }
        players.clear();
    }

    /** Löscht einen Ordner rekursiv (best effort), um alte Chrome-Profile aufzuräumen. */
    private static void deleteDir(Path dir) {
        try {
            if (!Files.exists(dir)) return;
            try (var s = Files.walk(dir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.delete(p); } catch (Exception ignored) { }
                });
            }
        } catch (Exception ignored) { }
    }

    /** Versteckt (SW_HIDE) alle Fenster des Prozesses, damit nur Ton läuft und nichts in der Taskleiste steht. */
    private void hideWindowsOf(Process p) {
        Thread t = new Thread(() -> {
            long end = System.currentTimeMillis() + 2000; // kurz nachfassen, falls Fenster später erscheinen
            while (System.currentTimeMillis() < end && p == audioProc && p.isAlive()) {
                java.util.Set<Long> pids = new java.util.HashSet<>();
                pids.add(p.pid());
                p.descendants().forEach(h -> pids.add(h.pid()));
                WinApi.hideProcessWindows(pids);
                try { Thread.sleep(150); } catch (InterruptedException e) { return; }
            }
        }, "yt-hide");
        t.setDaemon(true);
        t.start();
    }

    /** Minimaler Zugriff auf user32.dll über JNA, um Fenster per SW_HIDE auszublenden. */
    static final class WinApi {
        static void hideProcessWindows(java.util.Set<Long> pids) {
            try {
                com.sun.jna.platform.win32.User32 u = com.sun.jna.platform.win32.User32.INSTANCE;
                u.EnumWindows((hWnd, data) -> {
                    com.sun.jna.ptr.IntByReference pid = new com.sun.jna.ptr.IntByReference();
                    u.GetWindowThreadProcessId(hWnd, pid);
                    if (pids.contains((long) pid.getValue()) && u.IsWindowVisible(hWnd)) {
                        u.ShowWindow(hWnd, com.sun.jna.platform.win32.WinUser.SW_HIDE);
                    }
                    return true;
                }, null);
            } catch (Throwable ignored) { /* JNA/user32 nicht verfügbar -> Fenster bleibt eben sichtbar */ }
        }
    }

    private static String findBrowser() {
        String[] candidates = {
            env("ProgramFiles") + "\\Google\\Chrome\\Application\\chrome.exe",
            env("ProgramFiles(x86)") + "\\Google\\Chrome\\Application\\chrome.exe",
            env("LOCALAPPDATA") + "\\Google\\Chrome\\Application\\chrome.exe",
            env("ProgramFiles(x86)") + "\\Microsoft\\Edge\\Application\\msedge.exe",
            env("ProgramFiles") + "\\Microsoft\\Edge\\Application\\msedge.exe",
        };
        for (String c : candidates) {
            if (!c.startsWith("null") && Files.isRegularFile(Path.of(c))) return c;
        }
        return null;
    }

    private static String env(String name) {
        String v = System.getenv(name);
        return v == null ? "null" : v;
    }

    /** Eigene Player-Seite: spielt per YouTube-IFrame-API ab, fängt Eingaben ab und spielt bei Pause sofort weiter. */
    @GetMapping(value = "/player", produces = MediaType.TEXT_HTML_VALUE)
    public String player() {
        return """
            <!doctype html><html><head><meta charset="utf-8">
            <style>
              *{cursor:none !important} /* Mauszeiger ausblenden */
              html,body{margin:0;height:100%;background:#000;overflow:hidden}
              #p{position:fixed;inset:0;width:100%;height:100%;border:0}
              #block{position:fixed;inset:0;z-index:2} /* schluckt Klicks -> kein Pausieren */
            </style></head><body>
            <div id="p"></div><div id="block"></div>
            <script>
              const q = new URLSearchParams(location.search);
              const id = q.get('id');
              const mute = q.get('mute') === '1';
              const video = q.get('video') === '1';
              let hidden = false;
              let unmuted = false;
              // Eingaben abfangen, soweit die Seite das kann (OS-Kombis wie Alt+F4 kann der Browser nicht blocken)
              addEventListener('contextmenu', e => e.preventDefault());
              addEventListener('keydown', e => { e.preventDefault(); e.stopPropagation(); }, true);
              let player;
              function onYouTubeIframeAPIReady() {
                player = new YT.Player('p', {
                  videoId: id,
                  playerVars: { autoplay:1, controls:0, disablekb:1, fs:0, rel:0, modestbranding:1, playsinline:1 },
                  events: {
                    onReady: e => {
                      // immer stumm starten: stummes Autoplay ist im frischen Browser-Profil immer erlaubt
                      e.target.mute();
                      e.target.playVideo();
                    },
                    onStateChange: e => {
                      if (e.data === YT.PlayerState.PLAYING && !mute && !unmuted) {
                        // läuft -> jetzt entstummen -> Ton (bleibt ohne Geste erlaubt)
                        unmuted = true;
                        e.target.unMute();
                        e.target.setVolume(100);
                      }
                      if (e.data === YT.PlayerState.PAUSED) e.target.playVideo(); // nicht pausierbar
                      if (e.data === YT.PlayerState.ENDED && !mute) {
                        // nur das Tonfenster meldet das Ende; der Server schließt dann alle Fenster
                        fetch('/api/youtube/ended', { method: 'POST' }).finally(() => { try { window.close(); } catch (x) {} });
                      }
                    }
                  }
                });
              }
              const s = document.createElement('script');
              s.src = 'https://www.youtube.com/iframe_api';
              document.head.appendChild(s);
            </script></body></html>
            """;
    }

    /** Liest "runs[0].text" oder "simpleText" aus einem YouTube-Textknoten. */
    private static String text(JsonNode node) {
        JsonNode runs = node.path("runs");
        if (runs.isArray() && !runs.isEmpty()) return runs.get(0).path("text").asText("");
        return node.path("simpleText").asText("");
    }

    /** Schneidet ab Position 'start' das erste vollständige, balancierte JSON-Objekt {...} heraus. */
    private static String extractJsonObject(String s, int start) {
        int i = s.indexOf('{', start);
        if (i < 0) return null;
        int depth = 0;
        boolean inStr = false, esc = false;
        for (int p = i; p < s.length(); p++) {
            char c = s.charAt(p);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
            } else if (c == '"') inStr = true;
            else if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return s.substring(i, p + 1);
        }
        return null;
    }
}
