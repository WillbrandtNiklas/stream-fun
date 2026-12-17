package fun;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Zentrale Anmeldung der Steuer-Panels: prueft Zugangsdaten beim Status-Worker
 * (THEOHAK_WORKER + "/api/auth", autorisiert mit THEOHAK_SECRET) und verwaltet lokale
 * Sessions im Speicher. Sind THEOHAK_WORKER/THEOHAK_SECRET nicht gesetzt, ist die Anmeldung
 * deaktiviert und die App laeuft ungeschuetzt wie frueher (der neue Installer setzt die Env aber immer).
 */
@Component
public class AppAuth {
    public record Session(String username, String role, Instant expiry) { }

    private static final Duration TTL = Duration.ofDays(7);

    private final String workerUrl = trimEnv("THEOHAK_WORKER");
    private final String secret = trimEnv("THEOHAK_SECRET");
    private final boolean enabled = workerUrl != null && secret != null;
    private final SecureRandom rnd = new SecureRandom();
    private final String internalKey = randomHex(24);
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper json = new ObjectMapper();

    public boolean enabled() { return enabled; }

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
