package dev.stonyperms.core.local;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Captures the calling plugin/mod name and trimmed stack trace for verbose permission checks.
 *
 * <p>Uses {@link StackWalker} with {@code RETAIN_CLASS_REFERENCE} and is only invoked when
 * verbose recording is active so normal permission evaluations pay zero stack-walking cost.
 */
public final class VerboseCallerTracer {

    private static final int MAX_FRAMES = 8;
    private static final StackWalker WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private static volatile Function<Class<?>, String> platformOriginResolver;

    public record CallOrigin(String origin, List<String> stackTrace) {
        public static final CallOrigin EMPTY = new CallOrigin("", List.of());
    }

    private VerboseCallerTracer() {
    }

    /**
     * Registers a platform-specific class-to-plugin/mod resolver (e.g. Bukkit
     * {@code JavaPlugin.getProvidingPlugin} or Velocity plugin classloader lookup).
     */
    public static void registerPlatformOriginResolver(Function<Class<?>, String> resolver) {
        platformOriginResolver = resolver;
    }

    public static CallOrigin capture() {
        Function<Class<?>, String> resolver = platformOriginResolver;
        return WALKER.walk(stream -> {
            List<String> trace = new ArrayList<>(MAX_FRAMES);
            String origin = "";
            var it = stream.iterator();
            while (it.hasNext() && trace.size() < MAX_FRAMES) {
                StackWalker.StackFrame frame = it.next();
                String className = frame.getClassName();
                if (isInternalFrame(className)) {
                    continue;
                }
                if (origin.isEmpty()) {
                    origin = resolveOrigin(frame.getDeclaringClass(), className, resolver);
                }
                trace.add(formatFrame(frame));
            }
            if (origin.isEmpty() && trace.isEmpty()) {
                return CallOrigin.EMPTY;
            }
            return new CallOrigin(origin, List.copyOf(trace));
        });
    }

    static boolean isInternalFrame(String className) {
        if (className == null || className.isEmpty()) {
            return true;
        }
        return className.startsWith("java.")
                || className.startsWith("javax.")
                || className.startsWith("jdk.")
                || className.startsWith("sun.")
                || className.startsWith("dev.stonyperms.")
                || className.startsWith("org.bukkit.permissions.")
                || className.startsWith("com.velocitypowered.proxy.permission.")
                || className.startsWith("me.lucko.fabric.api.permissions.")
                || className.startsWith("net.neoforged.neoforge.server.permission.");
    }

    static String resolveOrigin(Class<?> declaringClass, String className, Function<Class<?>, String> resolver) {
        if (resolver != null && declaringClass != null) {
            try {
                String resolved = resolver.apply(declaringClass);
                if (resolved != null && !resolved.isBlank()) {
                    return resolved.trim();
                }
            } catch (Throwable ignored) {
                // Fall back to package-based derivation.
            }
        }
        return deriveOriginFromClassName(className);
    }

    static String deriveOriginFromClassName(String className) {
        if (className == null || className.isEmpty()) {
            return "";
        }
        if (className.startsWith("net.minecraft.")) return "minecraft";
        if (className.startsWith("org.bukkit.") || className.startsWith("org.spigotmc.") || className.startsWith("io.papermc.")) {
            return "paper";
        }
        if (className.startsWith("com.velocitypowered.")) return "velocity";
        if (className.startsWith("net.fabricmc.")) return "fabric";
        if (className.startsWith("net.neoforged.")) return "neoforge";
        if (className.startsWith("org.quiltmc.")) return "quilt";
        if (className.startsWith("com.mojang.brigadier.")) return "brigadier";

        String[] parts = className.split("\\.");
        // e.g. com.earth2me.essentials.commands.Commandfly -> essentials
        if (parts.length >= 4 && isTopLevelDomain(parts[0])) {
            return parts[2];
        }
        if (parts.length >= 2) {
            return parts[0];
        }
        return className;
    }

    private static boolean isTopLevelDomain(String seg) {
        return switch (seg.toLowerCase(Locale.ROOT)) {
            case "com", "org", "net", "io", "dev", "me", "gg", "xyz", "de", "fr", "uk", "eu", "app", "mc" -> true;
            default -> false;
        };
    }

    private static String formatFrame(StackWalker.StackFrame frame) {
        String file = frame.getFileName();
        int line = frame.getLineNumber();
        String loc = (file == null || file.isEmpty())
                ? "Unknown Source"
                : (line > 0 ? file + ":" + line : file);
        return frame.getClassName() + "." + frame.getMethodName() + "(" + loc + ")";
    }
}
