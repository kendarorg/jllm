package org.kendar.llm.web.spring;

import org.kendar.llm.web.commons.admin.SnapshotAdminApi;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** {@code /api/admin/sandbox/snapshots}: the workspace snapshot store. The admin gate has run. */
@RestController
@RequestMapping("/api/admin/sandbox/snapshots")
public class SnapshotAdminController {

    private final SnapshotAdminApi api;

    public SnapshotAdminController(SnapshotAdminApi api) {
        this.api = api;
    }

    @GetMapping
    public Map<String, Object> get() {
        return api.get();
    }

    @PutMapping
    public Map<String, Object> put(@RequestBody(required = false) Map<String, Object> body) {
        return api.put(body);
    }

    @GetMapping("/chats/{chatId}")
    public List<Map<String, Object>> ofChat(@PathVariable String chatId) {
        return api.ofChat(chatId);
    }
}
