package fun;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Anmeldung der Steuer-Panels: Login/Logout/Session. Zugangsdaten werden von {@link AppAuth} zentral
 *  beim Status-Worker geprueft; hier entsteht nur die lokale Session (HttpOnly-Cookie). */
@RestController
@RequestMapping("/api")
public class AuthController {
    static final String COOKIE = "theohak_app_session";
    private static final int MAX_AGE = 7 * 24 * 3600;

    private final AppAuth auth;

    public AuthController(AppAuth auth) { this.auth = auth; }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody(required = false) Map<String, String> body, HttpServletResponse res) {
        if (!auth.enabled()) return ResponseEntity.ok(Map.of("username", "", "role", "admin", "authDisabled", true));
        Map<String, String> b = body == null ? Map.of() : body;
        AppAuth.Session s = auth.login(b.get("username"), b.get("password"));
        if (s == null) return ResponseEntity.status(401).body(Map.of("error", "invalid"));
        String token = auth.createSession(s);
        res.addHeader("Set-Cookie", COOKIE + "=" + token + "; HttpOnly; Path=/; SameSite=Lax; Max-Age=" + MAX_AGE);
        return ResponseEntity.ok(Map.of("username", s.username(), "role", s.role(), "off", auth.isOff()));
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout(HttpServletRequest req, HttpServletResponse res) {
        auth.remove(readCookie(req));
        res.addHeader("Set-Cookie", COOKIE + "=; HttpOnly; Path=/; SameSite=Lax; Max-Age=0");
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @GetMapping("/session")
    public ResponseEntity<?> session(HttpServletRequest req) {
        if (!auth.enabled()) return ResponseEntity.ok(Map.of("username", "", "role", "admin", "authDisabled", true));
        AppAuth.Session s = auth.get(readCookie(req));
        if (s == null) return ResponseEntity.status(401).body(Map.of("error", "unauthorized"));
        return ResponseEntity.ok(Map.of("username", s.username(), "role", s.role(), "off", auth.isOff()));
    }

    static String readCookie(HttpServletRequest req) {
        if (req.getCookies() == null) return null;
        for (Cookie c : req.getCookies()) if (COOKIE.equals(c.getName())) return c.getValue();
        return null;
    }
}
