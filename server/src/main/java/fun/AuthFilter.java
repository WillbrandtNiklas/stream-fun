package fun;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Schuetzt alle Endpunkte: ohne gueltige Session sind nur Login/Session/Logout, die statischen
 * SPA-Dateien, die Player-Seite und die (mit internem Schluessel geschuetzten) Player-Rueckrufe
 * erreichbar. Alles andere (Streiche, Screenshot, /api/screen-stream, Audio-WebSockets) braucht eine
 * Anmeldung. Ist die Anmeldung deaktiviert ({@link AppAuth#enabled()} == false), laesst der Filter alles durch.
 */
@Component
@Order(1)
public class AuthFilter implements Filter {
    private final AppAuth auth;

    public AuthFilter(AppAuth auth) { this.auth = auth; }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest req = (HttpServletRequest) request;
        HttpServletResponse res = (HttpServletResponse) response;

        // Login/Session/Logout, statische SPA und die Player-Rueckrufe sind immer erreichbar
        // (auch im Aus-Zustand), damit die Oberflaeche laedt und man sich anmelden/den Zustand sehen kann.
        if (!auth.enabled() || isAllowed(req)) {
            chain.doFilter(request, response);
            return;
        }
        // Zentral auf "aus" geschaltet -> alle Steuer-Endpunkte sperren (TheoHak stillgelegt).
        if (auth.isOff()) {
            res.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            res.setHeader("content-type", "application/json; charset=utf-8");
            res.setHeader("cache-control", "no-store");
            res.getWriter().write("{\"error\":\"off\"}");
            return;
        }
        if (auth.get(AuthController.readCookie(req)) != null) {
            chain.doFilter(request, response);
            return;
        }
        res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        res.setHeader("content-type", "application/json; charset=utf-8");
        res.setHeader("cache-control", "no-store");
        res.getWriter().write("{\"error\":\"unauthorized\"}");
    }

    private boolean isAllowed(HttpServletRequest req) {
        String p = req.getRequestURI();
        // statische SPA-Dateien (alles ausserhalb /api und /ws)
        if (!p.startsWith("/api") && !p.startsWith("/ws")) return true;
        // Anmeldung ist immer offen
        if (p.equals("/api/login") || p.equals("/api/logout") || p.equals("/api/session")) return true;
        // Player-Seite ist harmlos (nur ein YouTube-Embed); die zustandsaendernden Rueckrufe
        // nur mit dem internen Schluessel, den der Server den lokalen Player-Fenstern mitgibt.
        if (p.equals("/api/player")) return true;
        if (p.equals("/api/youtube/ended") || p.equals("/api/youtube/hide")) {
            return auth.internalKey().equals(req.getParameter("k"));
        }
        return false;
    }
}
