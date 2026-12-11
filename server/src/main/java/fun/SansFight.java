package fun;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.LPARAM;
import com.sun.jna.platform.win32.WinDef.LRESULT;
import com.sun.jna.platform.win32.WinDef.WPARAM;
import com.sun.jna.platform.win32.WinUser;
import com.sun.jna.platform.win32.WinUser.HHOOK;
import com.sun.jna.platform.win32.WinUser.KBDLLHOOKSTRUCT;
import com.sun.jna.platform.win32.WinUser.LowLevelKeyboardProc;
import com.sun.jna.platform.win32.WinUser.MSG;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * Streich/Minispiel: startet den bestehenden fan-made "Sans Fight" (jcw87.github.io/c2-sans-fight,
 * ein Construct-2-Spiel) im Chrome-Kiosk-Vollbild auf dem Server-PC und legt dieselben Prank-Regeln
 * darum wie der Bosskampf.
 *
 * Das Spiel selbst wird NICHT nachgebaut – es wird nur die oeffentliche Seite geladen. Erkannt wird
 * lediglich der Spielzustand (die globale Variable HP des Construct-2-Runtimes) ueber das
 * DevTools-Protokoll (CDP): Java liest per Remote-Debugging regelmaessig die HP aus.
 *
 * ECHTE Effekte (bewusst, einvernehmlich):
 *  - Fenster laesst sich NICHT normal schliessen: ein globaler Low-Level-Keyboard-Hook schluckt
 *    Alt+F4, Alt+Tab, Strg+W, die Windows-Taste, Alt+Esc/Strg+Esc und F11.
 *  - Wer im Kampf stirbt (HP <= 0), loest ein echtes Herunterfahren mit Countdown aus (shutdown /s /t).
 *  - Strg+G bricht alles sofort ab (schliesst den Kiosk und annulliert ein eingeleitetes
 *    Herunterfahren). Zusaetzlich /api/sans-stop.
 */
@Component
public class SansFight {
    private static final String GAME_URL = "https://jcw87.github.io/c2-sans-fight/";
    private static final int SHUTDOWN_SECS = 30;
    private static final boolean TEST_NO_SHUTDOWN = false; // TEST: kein echter Shutdown, treibt Kampf bis Tod

    /**
     * EINMALIG injiziert: installiert im Spiel einen schnellen Beobachter (~30 ms), der HP/Layout selbst
     * findet (unabhaengig von den minifizierten Schluessel-Namen) und beim ersten HP<=0 im Kampf ein
     * BLEIBENDES Flag setzt. So kann der Tod nicht zwischen zwei langsamen Abfragen "verschwinden", wenn
     * das Spiel sofort zuruecksetzt. Vorhandene Flags bleiben erhalten (wichtig nach einem Reconnect).
     */
    private static final String INJECT_JS = """
        (function(){
          function locate(){
            var rt=(typeof cr_getC2Runtime==='function')?cr_getC2Runtime():null; if(!rt) return null;
            var gv=null;
            for(var k in rt){var v=rt[k];
              if(Array.isArray(v)&&v.length&&v.every(function(e){return e&&typeof e==='object'&&typeof e.name==='string';})){
                var hp=false,mx=false; for(var i=0;i<v.length;i++){if(v[i].name==='HP')hp=true; if(v[i].name==='MaxHP')mx=true;}
                if(hp&&mx){gv=v;break;}
              }
            }
            var lay=null;
            for(var k2 in rt){var v2=rt[k2];
              if(v2&&typeof v2==='object'&&!Array.isArray(v2)&&typeof v2.name==='string'&&(v2.name==='BattleScreen'||v2.name==='MainMenu')){lay=v2.name;break;}
            }
            var hp=null; if(gv){for(var j=0;j<gv.length;j++){if(gv[j].name==='HP'){hp=gv[j].data;break;}}}
            return {hp:hp, layout:lay};
          }
          window.__sansLocate = locate;
          if(typeof window.__sansDead!=='boolean') window.__sansDead=false;
          if(typeof window.__sansStarted!=='boolean') window.__sansStarted=false;
          if(!window.__sansTimer){
            window.__sansTimer = setInterval(function(){
              try{ var s=locate(); if(!s) return;
                if(s.layout==='BattleScreen' && s.hp>0) window.__sansStarted=true;
                if(window.__sansStarted && s.hp!==null && s.hp<=0) window.__sansDead=true;
              }catch(e){}
            }, 30);
          }
          return 'ok';
        })()
        """;

    /** Alle 250 ms abgefragt: liefert das bleibende Tod-Flag plus HP/Layout (fuer Log) als JSON-String. */
    private static final String POLL_JS = """
        (function(){try{
          var s = window.__sansLocate ? window.__sansLocate() : {hp:null,layout:null};
          return JSON.stringify({dead:!!window.__sansDead, started:!!window.__sansStarted,
                                 hp:s.hp, layout:s.layout, obs:!!window.__sansTimer});
        }catch(e){return 'ERR:'+e;}})()
        """;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    private final List<Process> procs = new CopyOnWriteArrayList<>();
    private final Path profileBase = Path.of(System.getProperty("java.io.tmpdir"), "stream-fun-sans");
    private final KeyHook hook = new KeyHook();

    private volatile boolean running;
    private volatile WebSocket ws;
    private Thread watcher;
    private volatile boolean shutdownArmed;
    private String lastLoggedLayout = "";
    private volatile String currentLayout = null;
    private volatile boolean autoStartDone = false; // Normal wurde gestartet (BattleScreen erreicht)
    private double lastLoggedHp = Double.NaN;

    /** Startet den Sans-Fight (oder frischt einen laufenden nicht an). */
    public synchronized void start() {
        if (running) return;
        running = true;
        lastLoggedLayout = "";
        currentLayout = null;
        autoStartDone = false;
        int port = freePort();
        try {
            launchKiosk(port);
        } catch (Throwable t) {
            running = false;
            cleanup();
            return;
        }
        hook.install();
        startWatcher(port);
    }

    /** Bricht alles ab: schliesst den Kiosk und annulliert ein eingeleitetes Herunterfahren. */
    public synchronized void stop() {
        if (!running) return;
        running = false;
        hook.uninstall();
        abortShutdown();
        cleanup();
    }

    private void cleanup() {
        try { WebSocket w = ws; if (w != null) w.abort(); } catch (Throwable ignored) { }
        ws = null;
        for (Process p : procs) {
            try { p.descendants().forEach(ProcessHandle::destroyForcibly); } catch (Throwable ignored) { }
            try { p.destroyForcibly(); } catch (Throwable ignored) { }
        }
        procs.clear();
    }

    // ----------------------------------------------------------------- Kiosk starten

    private void launchKiosk(int debugPort) throws Exception {
        String exe = findBrowser();
        if (exe == null) throw new IllegalStateException("kein Chrome/Edge gefunden");
        Path profile = profileBase.resolve(java.util.UUID.randomUUID().toString());
        Files.createDirectories(profile);

        GraphicsDevice primary = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice();
        Rectangle b = primary.getDefaultConfiguration().getBounds();

        List<String> cmd = new ArrayList<>(List.of(
                exe,
                "--user-data-dir=" + profile,
                "--no-first-run",
                "--no-default-browser-check",
                "--disable-session-crashed-bubble",
                "--autoplay-policy=no-user-gesture-required",
                "--disable-backgrounding-occluded-windows",
                "--disable-renderer-backgrounding",
                "--disable-background-timer-throttling",
                "--disable-features=CalculateNativeWinOcclusion,Translate",
                "--remote-debugging-port=" + debugPort,
                "--remote-allow-origins=*", // Chrome 111+: sonst lehnt es die CDP-WebSocket ab
                "--window-position=" + b.x + "," + b.y,
                "--window-size=" + b.width + "," + b.height,
                "--kiosk",
                GAME_URL));
        procs.add(new ProcessBuilder(cmd).start());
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

    private static int freePort() {
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) { return s.getLocalPort(); }
        catch (Exception e) { return 9333; }
    }

    // ----------------------------------------------------------------- CDP-Watcher (HP lesen)

    private void startWatcher(int port) {
        watcher = new Thread(() -> {
            while (running) {
                String wsUrl = discoverTarget(port);
                if (!running) return;
                if (wsUrl == null) { sleepMs(500); continue; }
                final AtomicInteger id = new AtomicInteger(1);
                try {
                    WebSocket w = http.newWebSocketBuilder()
                            .buildAsync(URI.create(wsUrl), new CdpListener())
                            .join();
                    ws = w;
                    System.out.println("sans: CDP verbunden, HP-Ueberwachung laeuft");
                    // Schnellen Tod-Beobachter im Spiel installieren (idempotent; behaelt ein gesetztes
                    // Flag nach einem Reconnect).
                    w.sendText("{\"id\":" + id.getAndIncrement()
                            + ",\"method\":\"Runtime.evaluate\",\"params\":{\"expression\":"
                            + json.writeValueAsString(INJECT_JS) + "}}", true);
                    while (running) {
                        String msg = "{\"id\":" + id.getAndIncrement()
                                + ",\"method\":\"Runtime.evaluate\",\"params\":{\"expression\":"
                                + json.writeValueAsString(POLL_JS) + ",\"returnByValue\":true}}";
                        try { w.sendText(msg, true); } catch (Throwable t) { break; }
                        // Auto-Start auf "Normal": im Menue (Cursor steht per Default auf Normal) bestaetigen,
                        // bis der Kampf laeuft. Danach keine Tasten mehr senden.
                        if (!autoStartDone) {
                            if ("BattleScreen".equals(currentLayout)) {
                                autoStartDone = true;
                                System.out.println("sans: Normal gestartet (BattleScreen)");
                            } else {
                                try {
                                    sendKey(w, id, 90, "KeyZ", "z");     // Z = bestaetigen
                                    sendKey(w, id, 13, "Enter", "Enter"); // Enter = bestaetigen (Fallback)
                                } catch (Throwable ignored) { }
                            }
                        } else if (TEST_NO_SHUTDOWN && !shutdownArmed) {
                            // TEST: Kampf antreiben (Dialoge/FIGHT bestaetigen), Seele steht still -> stirbt
                            try { sendKey(w, id, 90, "KeyZ", "z"); } catch (Throwable ignored) { }
                        }
                        Thread.sleep(250);
                    }
                } catch (InterruptedException ie) {
                    return;
                } catch (Throwable t) {
                    // Verbindung verloren -> unten neu verbinden. Der Beobachter laeuft im Spiel weiter und
                    // haelt ein bereits gesetztes Tod-Flag, bis wir es wieder auslesen koennen.
                }
                try { WebSocket old = ws; if (old != null) old.abort(); } catch (Throwable ignored) { }
                ws = null;
                if (running) { System.out.println("sans: CDP getrennt -> reconnect"); sleepMs(500); }
            }
        }, "sans-watcher");
        watcher.setDaemon(true);
        watcher.start();
    }

    private static void sleepMs(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); } }

    /** Sendet eine echte (trusted) Tastatureingabe an die Seite: keyDown + keyUp ueber CDP Input.dispatchKeyEvent. */
    private void sendKey(WebSocket w, AtomicInteger id, int vk, String code, String key) {
        String base = "\"windowsVirtualKeyCode\":" + vk + ",\"nativeVirtualKeyCode\":" + vk
                + ",\"code\":\"" + code + "\",\"key\":\"" + key + "\"";
        w.sendText("{\"id\":" + id.getAndIncrement()
                + ",\"method\":\"Input.dispatchKeyEvent\",\"params\":{\"type\":\"keyDown\"," + base + "}}", true);
        w.sendText("{\"id\":" + id.getAndIncrement()
                + ",\"method\":\"Input.dispatchKeyEvent\",\"params\":{\"type\":\"keyUp\"," + base + "}}", true);
    }

    /** Fragt Chrome nach dem Debug-Ziel (Seite) und liefert dessen WebSocket-URL; wartet, bis Chrome bereit ist. */
    private String discoverTarget(int port) {
        long end = System.currentTimeMillis() + 20000;
        while (running && System.currentTimeMillis() < end) {
            try {
                HttpResponse<String> r = http.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/list")).build(),
                        HttpResponse.BodyHandlers.ofString());
                JsonNode arr = json.readTree(r.body());
                for (JsonNode n : arr) {
                    if ("page".equals(n.path("type").asText()) && n.has("webSocketDebuggerUrl")) {
                        return n.get("webSocketDebuggerUrl").asText();
                    }
                }
            } catch (Throwable ignored) { }
            try { Thread.sleep(400); } catch (InterruptedException e) { return null; }
        }
        return null;
    }

    private final class CdpListener implements WebSocket.Listener {
        private final StringBuilder buf = new StringBuilder();

        @Override public void onOpen(WebSocket webSocket) { webSocket.request(1); }

        @Override public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String whole = buf.toString();
                buf.setLength(0);
                handle(whole);
            }
            webSocket.request(1);
            return null;
        }

        private void handle(String message) {
            try {
                JsonNode root = json.readTree(message);
                JsonNode val = root.path("result").path("result").path("value");
                if (val.isTextual()) onHpPayload(val.asText());
            } catch (Throwable ignored) { }
        }
    }

    /**
     * Verarbeitet eine Momentaufnahme aus dem Spiel. Der Tod kommt aus dem bleibenden Flag des
     * schnellen In-Game-Beobachters (nie verpasst, auch wenn das Spiel sofort zuruecksetzt).
     */
    private synchronized void onHpPayload(String payload) {
        if (!running) return;
        if (payload == null || payload.startsWith("ERR")) return;
        try {
            JsonNode n = json.readTree(payload);
            String layout = n.path("layout").asText("");
            currentLayout = layout;
            double hp = n.path("hp").isNumber() ? n.get("hp").asDouble() : Double.NaN;
            if (!layout.equals(lastLoggedLayout) || (TEST_NO_SHUTDOWN && hp != lastLoggedHp)) {
                lastLoggedLayout = layout;
                lastLoggedHp = hp;
                System.out.println("sans: HP=" + hp + " Layout=" + layout + " dead=" + n.path("dead").asBoolean());
            }
            if (n.path("dead").asBoolean(false) && !shutdownArmed) {
                System.out.println("sans: Tod erkannt -> Shutdown");
                die();
            }
        } catch (Throwable ignored) { }
    }

    // ----------------------------------------------------------------- Tod -> echtes Herunterfahren

    private void die() {
        if (shutdownArmed) return;
        shutdownArmed = true;
        if (TEST_NO_SHUTDOWN) { System.out.println("sans: [TEST] die() -> KEIN echter Shutdown"); return; }
        // running bleibt true, damit Strg+G/stop() den Countdown noch abbrechen kann; die() ist via
        // shutdownArmed idempotent, weitere HP-Auswertungen tun also nichts mehr.
        try {
            new ProcessBuilder("shutdown", "/s", "/t", String.valueOf(SHUTDOWN_SECS),
                    "/c", "GAME OVER. System wird heruntergefahren.").start();
        } catch (Throwable t) {
            shutdownArmed = false;
        }
    }

    private void abortShutdown() {
        if (!shutdownArmed) return;
        shutdownArmed = false;
        try { new ProcessBuilder("shutdown", "/a").start(); } catch (Throwable ignored) { }
    }

    // ----------------------------------------------------------------- Globaler, blockierender Keyboard-Hook

    /**
     * Globaler Low-Level-Tastaturhook: schluckt die ueblichen "Fenster schliessen/wechseln"-Tasten,
     * damit sich der Kiosk nicht einfach beenden laesst. Strg+G bricht den Streich ab.
     */
    private final class KeyHook {
        private HHOOK hhk;
        private Thread thread;
        private volatile boolean active;
        private LowLevelKeyboardProc proc; // stark referenzieren, sonst GC

        void install() {
            if (active) return;
            active = true;
            thread = new Thread(() -> {
                User32 u = User32.INSTANCE;
                proc = (int nCode, WPARAM wParam, KBDLLHOOKSTRUCT info) -> {
                    if (nCode >= 0) {
                        int msg = wParam.intValue();
                        boolean down = msg == WinUser.WM_KEYDOWN || msg == 0x0104 /* WM_SYSKEYDOWN */;
                        if (down) {
                            int vk = info.vkCode;
                            boolean ctrl = (u.GetAsyncKeyState(0x11) & 0x8000) != 0; // VK_CONTROL
                            boolean alt = (info.flags & 0x20) != 0                    // LLKHF_ALTDOWN
                                    || (u.GetAsyncKeyState(0x12) & 0x8000) != 0;      // VK_MENU
                            // Strg+G -> Abbruch (und schlucken, damit das Spiel kein 'G' bekommt)
                            if (ctrl && vk == 0x47 /* G */) { SwingLater(SansFight.this::stop); return BLOCK; }
                            if (shouldBlock(vk, ctrl, alt)) return BLOCK;
                        }
                    }
                    return u.CallNextHookEx(hhk, nCode, wParam, new LPARAM(Pointer.nativeValue(info.getPointer())));
                };
                try {
                    hhk = u.SetWindowsHookEx(WinUser.WH_KEYBOARD_LL, proc, Kernel32.INSTANCE.GetModuleHandle(null), 0);
                } catch (Throwable t) { hhk = null; }
                MSG m = new MSG();
                while (active) {
                    try { u.PeekMessage(m, null, 0, 0, 1 /* PM_REMOVE */); Thread.sleep(5); }
                    catch (InterruptedException e) { break; }
                    catch (Throwable t) { break; }
                }
            }, "sans-keyhook");
            thread.setDaemon(true);
            thread.start();
        }

        void uninstall() {
            active = false;
            try { if (hhk != null) { User32.INSTANCE.UnhookWindowsHookEx(hhk); hhk = null; } } catch (Throwable ignored) { }
            proc = null;
        }
    }

    /** Non-zero LRESULT aus dem Hook = Taste wird geschluckt (nicht weitergereicht). */
    private static final LRESULT BLOCK = new LRESULT(1);

    private static boolean shouldBlock(int vk, boolean ctrl, boolean alt) {
        if (alt && vk == 0x73) return true;            // Alt+F4
        if (alt && vk == 0x09) return true;            // Alt+Tab
        if (alt && vk == 0x1B) return true;            // Alt+Esc
        if (ctrl && vk == 0x1B) return true;           // Strg+Esc (Start)
        if (ctrl && vk == 0x57) return true;           // Strg+W (schliessen)
        if (vk == 0x5B || vk == 0x5C) return true;     // Windows-Taste (links/rechts)
        if (vk == 0x7A) return true;                   // F11 (Vollbild umschalten)
        return false;
    }

    private static void SwingLater(Runnable r) {
        try { new Thread(r, "sans-stop").start(); } catch (Throwable ignored) { }
    }
}
