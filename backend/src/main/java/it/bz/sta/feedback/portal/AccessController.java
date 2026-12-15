package it.bz.sta.feedback.portal;

import it.bz.sta.feedback.auth.CurrentUser;
import it.bz.sta.feedback.db.Db;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/portal")
public class AccessController {
    private final AccessService access;
    private final Db db;

    public AccessController(AccessService access, Db db) {
        this.access = access;
        this.db = db;
    }

    /** Same object get_portal_access returned, plus reply permission and owner flag. */
    @GetMapping("/access")
    public Map<String, Object> access() {
        UUID id = CurrentUser.required().id();
        Map<String, Object> result = new LinkedHashMap<>(access.access(id));
        db.as(id, jdbc -> {
            result.put("canReply", jdbc.queryForObject("select public.can_reply_to_feedback()", Boolean.class));
            result.put("isStaff", jdbc.queryForObject("select public.is_portal_staff()", Boolean.class));
            return null;
        });
        return result;
    }
}
