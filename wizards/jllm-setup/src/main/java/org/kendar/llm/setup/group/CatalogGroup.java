package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.web.commons.admin.ImageSettings;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Group 4 (web only): the container images roles may use, saved as the {@code web.sandboxImages} section. The same
 * strict read as the admin API ({@link ImageSettings#parse}) checks every entry; only images listed here can be picked.
 */
public final class CatalogGroup {

    public ObjectNode get(DraftService drafts) {
        ObjectNode out = Fields.MAPPER.createObjectNode();
        out.put("web", !IntegrationGroup.cliInterface(drafts));
        ImageSettings.Config config = stored(drafts);
        out.set("images", config.toJson().get("images"));
        return out;
    }

    public void put(DraftService drafts, JsonNode body) {
        if (IntegrationGroup.cliInterface(drafts)) {
            throw SetupException.badRequest("The image catalog is for the web interface only");
        }
        ObjectNode in = Fields.object(body, "The image catalog");
        ArrayNode images = Fields.array(in.get("images"), "images");
        ObjectNode candidate = Fields.MAPPER.createObjectNode();
        candidate.set("images", images);
        String scriptImage = stored(drafts).scriptImage();
        if (scriptImage != null) {
            candidate.put("scriptImage", scriptImage);
        }
        ImageSettings.Config checked = validate(candidate);
        Map<String, JsonNode> sections = new LinkedHashMap<>(drafts.sections());
        if (checked.images().isEmpty() && checked.scriptImage() == null) {
            sections.remove(ImageSettings.SECTION);
        } else {
            sections.put(ImageSettings.SECTION, checked.toJson());
        }
        drafts.save(sections);
    }

    /** One catalog entry checked on its own, as it would be stored; used by the Docker check before the entry is added. */
    public static ImageSettings.Entry check(JsonNode raw) {
        ArrayNode list = Fields.MAPPER.createArrayNode().add(Fields.object(raw, "An image"));
        ObjectNode wrapper = Fields.MAPPER.createObjectNode();
        wrapper.set("images", list);
        return validate(wrapper).images().get(0);
    }

    static ImageSettings.Config stored(DraftService drafts) {
        JsonNode section = drafts.sections().get(ImageSettings.SECTION);
        if (section == null) {
            return ImageSettings.Config.NONE;
        }
        return validate(section);
    }

    private static ImageSettings.Config validate(JsonNode node) {
        try {
            return ImageSettings.parse(node);
        } catch (IllegalArgumentException e) {
            throw SetupException.badRequest(e.getMessage());
        }
    }
}
