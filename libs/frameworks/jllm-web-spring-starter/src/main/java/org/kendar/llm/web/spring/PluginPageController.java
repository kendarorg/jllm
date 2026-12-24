package org.kendar.llm.web.spring;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.kendar.llm.web.commons.plugins.PluginPages;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** The pages of the plugins: the list, and the static files served without authentication (see {@link PluginPages}). */
@RestController
public class PluginPageController {

    private final PluginPages pages;

    public PluginPageController(PluginPages pages) {
        this.pages = pages;
    }

    @GetMapping("/api/plugins")
    public List<Map<String, Object>> list() {
        return pages.list();
    }

    /** Sets the headers on the response itself: they replace those of the {@link SecurityHeadersFilter}. */
    @GetMapping(PluginPages.PATH)
    public void file(HttpServletRequest request, HttpServletResponse response) throws IOException {
        PluginPages.File file = pages.file(ApiInterceptor.path(request));
        response.setHeader("Content-Security-Policy", pages.policy(file.id(),
                request.getScheme() + "://" + request.getHeader("Host"), request.getContextPath()));
        // the frame has the origin "null": its module scripts and fonts are fetched with CORS, without credentials
        response.setHeader("Access-Control-Allow-Origin", "*");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Cache-Control", "no-cache");
        response.setContentType(file.contentType());
        response.setContentLength(file.body().length);
        response.getOutputStream().write(file.body());
    }
}
