package fun;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Zentrale Anmeldung der Steuer-Panels: prueft Zugangsdaten beim Status-Worker
 * (THEOHAK_WORKER + "/api/auth", autorisiert mit THEOHAK_SECRET) und verwaltet lokale
 * Sessions im Speicher. Worker-URL + Secret kommen bevorzugt aus der Umgebung
 * (THEOHAK_WORKER/THEOHAK_SECRET, vom neuen Installer gesetzt); fehlen sie (alte Installation,
 * App per Auto-Update aktualisiert), liest die App sie aus der lokalen agent.ps1 des Watchdogs.
 * So funktioniert die Anmeldung auch auf PCs, die noch den alten Watchdog fahren, ohne Neuinstallation.
 * Findet sich gar kein Secret, ist die Anmeldung deaktiviert und die App laeuft ungeschuetzt wie frueher.
 *
 * Ausserdem pollt die App den zentralen Soll-Zustand (an/aus) dieses PCs. Steht er auf "aus",
 * sperrt {@link AuthFilter} alle Steuer-Endpunkte (und der Live-Stream bricht ab) -> der TheoHak
 * ist aus der Ferne stillgelegt und jederzeit wieder einschaltbar. (Fail-open: bei Worker-Stoerung "an".)
 */
@Component
public class AppAuth {
    public record Session(String username, String role, Instant expiry) { }

    private static final Duration TTL = Duration.ofDays(7);

    private final String workerUrl;
    private final String secret;
    private final boolean enabled;
    private volatile boolean serviceOff = false;

    private final SecureRandom rnd = new SecureRandom();
    private final String internalKey = randomHex(24);
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper json = new ObjectMapper();

    public AppAuth() {
        String w = trimEnv("THEOHAK_WORKER");
        String s = trimEnv("THEOHAK_SECRET");
        if (w == null || s == null) {
            String[] local = readLocalCreds();
            if (local != null) {
                if (w == null) w = local[0];
                if (s == null) s = local[1];
            }
        }
        this.workerUrl = w;
        this.secret = s;
        this.enabled = w != null && s != null;
    }

    public boolean enabled() { return enabled; }

    /** true, wenn dieser PC zentral auf "aus" geschaltet ist (dann sperrt der Filter die Steuerung). */
    public boolean isOff() { return enabled && serviceOff; }

    /** Interner Schluessel, mit dem die lokalen Player-Fenster die Anmeldung umgehen. */
    public String internalKey() { return internalKey; }

    /** Prueft Zugangsdaten beim Worker. Liefert bei Erfolg eine (noch nicht gespeicherte) Session, sonst null. */
    public Session login(String username, String password) {
        if (!enabled) return null;
        try {
            String body = json.writeValueAsString(Map.of(
                    "username", username == null ? "" : username,
                    "password", password == null ? "" : password));
            HttpRequest req = HttpRequest.newBuilder(URI.create(workerUrl + "/api/auth"))
                    .header("content-type", "application/json")
                    .header("x-install-secret", secret)
                    .timeout(Duration.ofSeconds(12))
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) return null;
            JsonNode n = json.readTree(res.body());
            if (!n.path("ok").asBoolean(false)) return null;
            return new Session(n.path("username").asText(username), n.path("role").asText("user"),
                    Instant.now().plus(TTL));
        } catch (Exception e) {
            return null;
        }
    }

    public String createSession(Session s) {
        String token = randomHex(32);
        sessions.put(token, s);
        return token;
    }

    public Session get(String token) {
        if (token == null) return null;
        Session s = sessions.get(token);
        if (s == null) return null;
        if (s.expiry().isBefore(Instant.now())) { sessions.remove(token); return null; }
        return s;
    }

    public void remove(String token) {
        if (token != null) sessions.remove(token);
    }

    /** Hintergrund-Poller fuer den Soll-Zustand (an/aus). Nur aktiv, wenn Worker + Secret bekannt sind. */
    @PostConstruct
    void startStatePoll() {
        if (!enabled) return;
        Thread t = new Thread(this::pollLoop, "theohak-state-poll");
        t.setDaemon(true);
        t.start();
    }

    private void pollLoop() {
        String name = System.getenv("COMPUTERNAME");
        if (name == null || name.isBlank()) name = "unknown";
        String url = workerUrl + "/api/state?name=" + URLEncoder.encode(name, StandardCharsets.UTF_8);
        while (true) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .header("x-install-secret", secret)
                        .timeout(Duration.ofSeconds(12))
                        .GET().build();
                HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() == 200) {
                    JsonNode n = json.readTree(res.body());
                    serviceOff = "off".equals(n.path("state").asText("on"));
                } else {
                    serviceOff = false; // fail-open: Worker-Stoerung soll den PC nicht stilllegen
                }
            } catch (Exception e) {
                serviceOff = false; // fail-open
            }
            try { Thread.sleep(15000); } catch (InterruptedException e) { return; }
        }
    }

    /** Liest Worker-URL + Install-Secret aus der lokalen agent.ps1 des Watchdogs (falls vorhanden). */
    private static String[] readLocalCreds() {
        Pattern pWorker = Pattern.compile("\\$WorkerUrl\\s*=\\s*'([^']*)'");
        Pattern pSecret = Pattern.compile("\\$InstallSecret\\s*=\\s*'([^']*)'");
        String[] candidates = {
                "agent.ps1",
                System.getProperty("user.dir", ".") + java.io.File.separator + "agent.ps1",
                "C:\\TheoHak\\agent.ps1"
        };
        for (String cand : candidates) {
            try {
                Path p = Path.of(cand);
                if (!Files.isRegularFile(p)) continue;
                String txt = Files.readString(p, StandardCharsets.UTF_8);
                Matcher ms = pSecret.matcher(txt);
                if (!ms.find()) continue;
                String sec = ms.group(1);
                if (sec == null || sec.isBlank() || sec.startsWith("__")) continue; // leer/Platzhalter
                Matcher mw = pWorker.matcher(txt);
                String wrk = mw.find() ? mw.group(1) : null;
                if (wrk == null || wrk.isBlank() || wrk.startsWith("__")) wrk = "https://status.sheesheo.de";
                return new String[]{ wrk, sec };
            } catch (Exception ignore) {
                // naechsten Kandidaten versuchen
            }
        }
        return null;
    }

    private String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        rnd.nextBytes(b);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        return sb.toString();
    }

    private static String trimEnv(String name) {
        String v = System.getenv(name);
        if (v == null) return null;
        v = v.trim();
        return v.isEmpty() ? null : v;
    }
}
