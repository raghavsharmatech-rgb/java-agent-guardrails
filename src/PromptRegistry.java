package guardrails;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Feature flags -> prompt versions you can roll back.
 *
 * Prompts are versioned like config. Changing one line can quietly break cases that worked yesterday,
 * so every change is a new version, and going back is one call instead of a redeploy.
 */
public final class PromptRegistry {

    private final Map<String, List<String>> versions = new HashMap<>();
    private final Map<String, Integer> active = new HashMap<>();

    /** Adds a new version and makes it active. Returns its version number (starting at 1). */
    public synchronized int publish(String name, String template) {
        List<String> list = versions.computeIfAbsent(name, n -> new ArrayList<>());
        list.add(template);
        active.put(name, list.size());
        return list.size();
    }

    public synchronized void activate(String name, int version) {
        List<String> list = versions.get(name);
        if (list == null || version < 1 || version > list.size()) {
            throw new IllegalArgumentException("No version " + version + " of prompt '" + name + "'");
        }
        active.put(name, version);
    }

    /** Goes back to the previous version. */
    public synchronized int rollback(String name) {
        int v = activeVersion(name);
        if (v <= 1) throw new IllegalStateException("Prompt '" + name + "' has no earlier version");
        active.put(name, v - 1);
        return v - 1;
    }

    public synchronized int activeVersion(String name) {
        Integer v = active.get(name);
        if (v == null) throw new IllegalArgumentException("Unknown prompt '" + name + "'");
        return v;
    }

    /** Renders the active version, replacing {{key}} placeholders. Fails on any placeholder left unfilled. */
    public synchronized String render(String name, Map<String, String> vars) {
        String out = versions.get(name).get(activeVersion(name) - 1);
        for (var e : vars.entrySet()) out = out.replace("{{" + e.getKey() + "}}", e.getValue());
        int open = out.indexOf("{{");
        if (open >= 0) throw new IllegalArgumentException("Unfilled placeholder in prompt '" + name + "': " + out.substring(open));
        return out;
    }
}
