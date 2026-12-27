package dev.stonyperms.core;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Reimplements the evaluation order of stonyperms-gate/engine on top of a
 * resolved snapshot:
 *
 * <ol>
 *   <li>user nodes: exact > wildcard/pattern, breaking ties by context specificity</li>
 *   <li>each inherited group in descending weight: exact > wildcard/pattern, context specificity</li>
 * </ol>
 */
public final class PermissionResolver {

    public Decision resolve(Snapshot snapshot, String permission, Map<String, String> contexts) {
        return resolve(snapshot, permission, contexts, Instant.now().getEpochSecond());
    }

    public Decision resolve(Snapshot snapshot, String permission, Map<String, String> contexts, long nowEpochSeconds) {
        if (snapshot == null) {
            return Decision.undefined("none (nil user)");
        }
        if (permission == null) {
            return Decision.undefined("default (undefined)");
        }
        String target = permission.toLowerCase(Locale.ROOT).trim();
        if (target.isEmpty()) {
            return Decision.undefined("default (undefined)");
        }

        for (Map.Entry<String, List<Node>> entry : sources(snapshot).entrySet()) {
            String source = entry.getKey();
            List<Node> nodes = entry.getValue();
            if (nodes.isEmpty()) {
                continue;
            }

            Node bestNode = null;
            Node.MatchResult bestMatch = null;
            for (Node node : nodes) {
                if (!node.active(nowEpochSeconds, contexts)) {
                    continue;
                }
                Node.MatchResult mr = node.evaluateMatch(target);
                if (!mr.matched()) {
                    continue;
                }
                if (bestNode == null || isBetterMatch(node, mr, bestNode, bestMatch)) {
                    bestNode = node;
                    bestMatch = mr;
                }
            }
            if (bestNode != null) {
                String base = "user".equals(source) ? "user" : source;
                String src = bestMatch.exact()
                        ? ("user".equals(source) ? "user:direct" : base)
                        : base + ":wildcard (" + bestNode.key() + ")";
                return new Decision(Tri.of(bestNode.value()), src);
            }
        }

        Decision synthetic = syntheticGroupDecision(snapshot, target);
        if (synthetic != null) {
            return synthetic;
        }
        return Decision.undefined("default (undefined)");
    }

    private static Decision syntheticGroupDecision(Snapshot snapshot, String target) {
        String groupName;
        boolean primaryOnly;
        if (target.startsWith("stonyperms.primarygroup.")) {
            groupName = target.substring("stonyperms.primarygroup.".length()).trim();
            primaryOnly = true;
        } else if (target.startsWith("bettertab.role.")) {
            groupName = target.substring("bettertab.role.".length()).trim();
            primaryOnly = true;
        } else if (target.startsWith("stonyperms.group.")) {
            groupName = target.substring("stonyperms.group.".length()).trim();
            primaryOnly = false;
        } else if (target.startsWith("group.")) {
            groupName = target.substring("group.".length()).trim();
            primaryOnly = false;
        } else {
            return null;
        }
        if (groupName.isEmpty()) {
            return null;
        }
        String primary = snapshot.user().primaryGroup();
        if (primary == null || primary.isBlank()) {
            primary = "default";
        }
        if (primary.equalsIgnoreCase(groupName)) {
            return new Decision(
                    Tri.TRUE,
                    (primaryOnly ? "synthetic:primarygroup:" : "synthetic:group:") + groupName);
        }
        if (primaryOnly) {
            return null;
        }
        for (GroupRef group : snapshot.groups()) {
            if (group.name().equalsIgnoreCase(groupName)) {
                return new Decision(Tri.TRUE, "synthetic:group:" + groupName);
            }
        }
        return null;
    }

    private static boolean isBetterMatch(
            Node candidate, Node.MatchResult candMr, Node current, Node.MatchResult curMr) {
        if (candMr.exact() != curMr.exact()) {
            return candMr.exact();
        }
        int candCtx = candidate.contexts().size();
        int curCtx = current.contexts().size();
        if (candMr.exact()) {
            if (candCtx != curCtx) {
                return candCtx > curCtx;
            }
            if (candMr.specificityScore() != curMr.specificityScore()) {
                return candMr.specificityScore() > curMr.specificityScore();
            }
            return !candidate.value() && current.value();
        }
        if (candMr.specificityScore() != curMr.specificityScore()) {
            return candMr.specificityScore() > curMr.specificityScore();
        }
        if (candCtx != curCtx) {
            return candCtx > curCtx;
        }
        return !candidate.value() && current.value();
    }

    /**
     * Materializes every requested permission that has a defined value. This is
     * used by the Paper adapter, which must publish concrete Bukkit
     * permissions instead of relying on wildcard expansion.
     */
    public Map<String, Boolean> materialize(
            Snapshot snapshot, Collection<String> permissions, Map<String, String> contexts) {
        Map<String, Boolean> result = new LinkedHashMap<>();
        if (snapshot == null || permissions == null) {
            return result;
        }
        long now = Instant.now().getEpochSecond();
        for (String permission : permissions) {
            if (permission == null) {
                continue;
            }
            String target = permission.toLowerCase(Locale.ROOT).trim();
            if (target.isEmpty() || result.containsKey(target)) {
                continue;
            }
            Decision decision = resolve(snapshot, target, contexts, now);
            if (decision.defined()) {
                result.put(target, decision.value() == Tri.TRUE);
            }
        }
        return result;
    }

    private Map<String, List<Node>> sources(Snapshot snapshot) {
        Map<String, List<Node>> sources = new LinkedHashMap<>();
        sources.put("user", new ArrayList<>());
        for (GroupRef group : snapshot.groups()) {
            sources.putIfAbsent("group:" + group.name(), new ArrayList<>());
        }
        for (Node node : snapshot.nodes()) {
            String source = node.user() ? "user" : node.source();
            sources.computeIfAbsent(source, ignored -> new ArrayList<>()).add(node);
        }
        return sources;
    }
}
