package com.minescript.addons.client;

import com.minescript.addons.config.ModConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public class MinescriptErrorHandler {
    public static String lastError = null;
    private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor();

    // Coalescing: flush only via the scheduler (never on intermediate lines).
    // A flush prints the prompt only when the burst looks finished (job-end
    // marker, closed tail, or max hold); unfinished bursts accumulate silently
    // and re-arm, so clumped pipe output can't split one traceback into many
    // prompts. Buffering is per job/script: separate jobs never share a buffer,
    // so concurrent jobs cannot merge unrelated tracebacks.
    private static final long FLUSH_DELAY_MILLIS = 1500;
    private static final long MAX_HOLD_MILLIS = 8000;
    private static final long PER_JOB_COOLDOWN_MILLIS = 2000;
    private static final int MAX_COPIED_CHARS = 8000;
    private static final int MAX_TRACKED_BURSTS = 128;
    private static final ConcurrentHashMap<String, Long> lastPromptByJob = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Burst> bursts = new ConcurrentHashMap<>();
    // Set directly by mixins from the Job instance, no regex needed.
    private static volatile String currentJob = "";

    /** One in-flight error burst. All mutable state is guarded by {@code synchronized (burst)}. */
    private static final class Burst {
        final String key;
        final StringBuilder buffer = new StringBuilder();
        String heldError = null;
        long burstStartTime = 0;
        ScheduledFuture<?> pendingSend = null;
        volatile String jobLabel = "";
        volatile Object jobRef = null;

        Burst(String key) {
            this.key = key;
        }
    }

    // Scheduled at FLUSH_DELAY_MILLIS after the last line of a burst.

    /** Called by JobMixin when a job writes to stderr. Has direct job context. */
    public static void onJobStderr(int jobId, String[] command, String text) {
        onJobStderr(jobId, command, text, null);
    }

    public static void onJobStderr(int jobId, String[] command, String text, Object jobRef) {
        currentJob = String.valueOf(jobId);
        handleMessage(formatJobMessage(jobId, command, text), jobKey(jobId, command),
            String.valueOf(jobId), jobRef);
    }

    /** Called by JobMixin when a job logs an exception. Has direct job context. */
    public static void onJobException(int jobId, String[] command, Exception e) {
        onJobException(jobId, command, e, null);
    }

    public static void onJobException(int jobId, String[] command, Exception e, Object jobRef) {
        currentJob = String.valueOf(jobId);
        StringWriter sw = new StringWriter();
        e.printStackTrace(new PrintWriter(sw));
        handleMessage(formatJobMessage(jobId, command, sw.toString()), jobKey(jobId, command),
            String.valueOf(jobId), jobRef);
    }

    /** Called by SystemMessageQueueMixin for system-level errors without job context. */
    public static void onSystemError(String message) {
        handleMessage(message, systemKeyFor(message), null, null);
    }

    /** Called by SystemMessageQueueMixin for info messages (job status, etc.). */
    public static void onSystemInfo(String message) {
        trackJobContext(message);
    }

    private static String jobKey(int jobId, String[] command) {
        String script = scriptName(command);
        return "job:" + jobId + (script.isEmpty() ? "" : ":" + script);
    }

    private static String scriptName(String[] command) {
        if (command == null || command.length == 0 || command[0] == null) return "";
        String cmd = command[0].replace('\\', '/');
        int slash = cmd.lastIndexOf('/');
        return slash >= 0 ? cmd.substring(slash + 1) : cmd;
    }

    private static String systemKeyFor(String text) {
        String byScript = resolveScriptKey(text);
        if (byScript != null) return byScript;
        return currentJob.isEmpty() ? "system" : "job:" + currentJob;
    }

    private static String formatJobMessage(int jobId, String[] command, String text) {
        String cmd = (command != null && command.length > 0) ? command[0] : "?";
        return String.format("[%d] %s %s", jobId, cmd, text);
    }

    private static void handleMessage(String text, String key, String jobLabel, Object jobRef) {
        trackJobContext(text);
        if (!isMinescriptRelated(text)) {
            return;
        }
        // Opportunistic cleanup of idle bursts (bounded map, no mutation inside computeIfAbsent).
        if (bursts.size() >= MAX_TRACKED_BURSTS) {
            bursts.entrySet().removeIf(e -> {
                synchronized (e.getValue()) {
                    return e.getValue().buffer.length() == 0 && e.getValue().heldError == null;
                }
            });
        }
        Burst burst = bursts.computeIfAbsent(key, Burst::new);
        synchronized (burst) {
            if (jobRef != null) burst.jobRef = jobRef;
            if (jobLabel != null && !jobLabel.isEmpty()) burst.jobLabel = jobLabel;

            // The same exception can arrive via both JobMixin (full stack trace) and
            // SystemMessageQueueMixin (logJobException's logUserError). Drop exact/core-line
            // duplicates already present in this burst so neither copy is doubled.
            if (isDuplicateInBuffer(burst.buffer, text)) {
                return;
            }

            boolean errorText = isErrorText(text, burst.buffer.length() == 0);
            boolean continuation = !errorText && isContinuationLine(text, burst.buffer);
            if (!errorText && !continuation) {
                return;
            }

            if (errorText && burst.buffer.length() > 0 && bufferHasJobEnd(burst.buffer.toString())) {
                // The buffered burst already closed with a job-end marker,
                // so this line starts a new error. Flush first so the two
                // are never combined into one prompt/copy, even when both
                // arrive inside a single flush window.
                flushError(burst);
            }
            if (burst.buffer.length() == 0) {
                burst.buffer.append(text);
                if (burst.heldError == null) {
                    burst.burstStartTime = System.currentTimeMillis();
                }
            } else {
                burst.buffer.append("\n").append(text);
            }

            if (burst.pendingSend != null) {
                burst.pendingSend.cancel(false);
            }
            burst.pendingSend = SCHEDULER.schedule(() -> flushError(burst), FLUSH_DELAY_MILLIS, TimeUnit.MILLISECONDS);
        }
    }

    /** True if this exact text, or its exception core line, is already in the burst buffer. */
    private static boolean isDuplicateInBuffer(StringBuilder buffer, String text) {
        if (buffer.length() == 0) return false;
        if (text.length() > 20 && buffer.indexOf(text) >= 0) return true;
        String core = coreLine(text);
        return core != null && buffer.indexOf(core) >= 0;
    }

    private static String coreLine(String text) {
        for (String line : text.split("\\R")) {
            String trimmed = line.trim();
            if ((trimmed.contains("Exception") || trimmed.contains("Error:"))
                    && trimmed.length() > 8) {
                return trimmed;
            }
        }
        return null;
    }

    /**
     * Remembers which job the latest status line belongs to (e.g. "[1] Running",
     * "[1] Exited...", "Exception in job 1"), so traceback bodies carrying no
     * job ID can still be attributed to their job.
     */
    private static void trackJobContext(String text) {
        if (text.startsWith("[") && text.contains("]")) {
            int end = text.indexOf(']');
            if (end > 1) {
                currentJob = text.substring(1, end);
            }
        }
    }

    /** Script-name key from a ".py\", line" / ".pyj\", line" frame, or null. Job IDs recycle, script names collide less. */
    private static String resolveScriptKey(String fullError) {
        String script = scriptFromFrame(fullError, ".py\", line");
        if (script == null) script = scriptFromFrame(fullError, ".pyj\", line");
        return script == null ? null : "script:" + script;
    }

    private static String scriptFromFrame(String text, String marker) {
        int idx = text.indexOf(marker);
        if (idx <= 0) return null;
        int start = text.lastIndexOf(' ', idx);
        if (start < 0) return null;
        String script = text.substring(start + 1, idx);
        if (script.contains("/")) {
            script = script.substring(script.lastIndexOf('/') + 1);
        }
        script = script.replace('\\', '/');
        if (script.contains("/")) {
            script = script.substring(script.lastIndexOf('/') + 1);
        }
        return script.isEmpty() ? null : script;
    }

    /**
     * Resolves the grouping/cooldown key for a flushed burst. Uses the script name
     * from the error text when available (job IDs recycle, so "[1] test" and
     * "[1] exchange" would otherwise collide), else the owning job.
     */
    private static String resolveJobKey(String fullError, String jobLabel) {
        String byScript = resolveScriptKey(fullError);
        if (byScript != null) return byScript;
        String label = (jobLabel != null && !jobLabel.isEmpty()) ? jobLabel : currentJob;
        return label.isEmpty() ? "" : "job:" + label;
    }

    private static boolean isMinescriptRelated(String text) {
        return text.contains("Minescript")
            || text.contains("minescript")
            || text.contains("Traceback")
            || text.contains("File \"")
            || text.contains(".py\", line")
            || text.contains(".pyj\", line")
            || text.contains("Error:")
            || text.contains("Exception:")
            || text.contains("Exception in job")
            || text.contains("Exited with error code")
            || text.contains("SyntaxError")
            || text.contains("NameError")
            || text.contains("TypeError")
            || text.contains("ValueError")
            || text.contains("KeyError")
            || text.contains("IndexError")
            || text.contains("AttributeError")
            || text.contains("ImportError")
            || text.contains("ModuleNotFoundError")
            || text.contains("RuntimeError")
            || text.contains("ZeroDivisionError")
            || text.contains("ClassNotFoundException");
    }

    private static boolean isErrorText(String text, boolean bufferEmpty) {
        if (text.contains("Traceback (most recent call last)")) return true;
        if (text.contains("File \"")) return true;
        if (text.contains(".py\", line")) return true;
        if (text.contains(".pyj\", line")) return true;
        if (text.contains("Error:") && !text.contains("Minescript built-in")) return true;
        if (text.contains("Exception:")) return true;
        if (text.contains("Exception in job")) return true;
        if (text.contains("Exited with error code")) return true;
        if (text.startsWith("  ") && !bufferEmpty) return true;
        if (text.contains("No Minescript command named")) return true;
        return false;
    }

    /**
     * Continuation lines inside a single traceback that carry no error keyword
     * themselves (carets, truncated frames, chained-exception headers). Only
     * recognized while a buffer is open, so normal chat is never swallowed.
     * Joining them keeps one traceback in one buffer (one prompt) and keeps
     * the copied text complete.
     */
    private static boolean isContinuationLine(String text, StringBuilder buffer) {
        if (buffer.length() == 0) return false;
        String stripped = text.stripLeading();
        if (stripped.startsWith("^^^")) return true;
        if (stripped.startsWith("...")) return true;
        if (text.contains("another exception occurred")) return true;
        if (text.contains("direct cause of the following exception")) return true;
        return false;
    }

    /** Whether the open buffer already contains a job-end marker. */
    private static boolean bufferHasJobEnd(String text) {
        return text.contains("Exited with error code")
            || text.contains("Exception in job");
    }

    /**
     * Whether a drained burst looks finished. Job-end markers always close a
     * burst. Otherwise a tail that looks like mid-traceback (indented frame /
     * source / caret line, or a chained-exception header) means more lines may
     * still arrive. Anything else (lone warning, "no command", ...) prompts
     * right away instead of hanging the prompt on the max hold.
     */
    private static boolean isBurstComplete(String text) {
        if (text.contains("Exited with error code")) return true;
        if (text.contains("Exception in job")) return true;
        String tail = text.substring(text.lastIndexOf('\n') + 1);
        if (tail.matches("\\s+.*")) return false;
        String stripped = tail.stripLeading();
        return !(stripped.startsWith("File \"")
            || stripped.startsWith("Traceback")
            || stripped.startsWith("^^^")
            || stripped.startsWith("...")
            || stripped.contains("another exception occurred")
            || stripped.contains("direct cause of the following exception"));
    }

    private static void flushError(Burst burst) {
        synchronized (burst) {
            flushErrorLocked(burst);
        }
    }

    private static void flushErrorLocked(Burst burst) {
        if (burst.pendingSend != null) {
            burst.pendingSend.cancel(false);
            burst.pendingSend = null;
        }

        if (burst.buffer.length() == 0 && burst.heldError == null) {
            bursts.remove(burst.key, burst);
            return;
        }

        String fullError = burst.buffer.toString();
        burst.buffer.setLength(0);

        long now = System.currentTimeMillis();
        String combined = burst.heldError == null ? fullError : burst.heldError + "\n" + fullError;
        String jobKey = resolveJobKey(combined, burst.jobLabel);
        boolean recent =
            now - lastPromptByJob.getOrDefault(jobKey, 0L) < PER_JOB_COOLDOWN_MILLIS;
        boolean complete = isBurstComplete(combined);
        boolean holdExpired = now - burst.burstStartTime >= MAX_HOLD_MILLIS;

        boolean mappingsMissing = combined.contains("ClassNotFoundException: net.minecraft.client.Minecraft");
        // Respect a Minescript stderr redirect of LOG/NULL and any stderr ignore
        // pattern when we can observe them (best-effort reflection; see probe below).
        // The error is still recorded for the explicit /minescriptcopy command.
        boolean suppressPrompt = isSuppressedByMinescriptConfig(burst.jobRef, combined);

        Minecraft client = Minecraft.getInstance();
        if (client == null || client.player == null) {
            if (!complete && !holdExpired && !recent) {
                burst.heldError = combined;
                burst.pendingSend = SCHEDULER.schedule(() -> flushError(burst), FLUSH_DELAY_MILLIS, TimeUnit.MILLISECONDS);
            }
            return;
        }

        boolean autoCopy = !suppressPrompt && ModConfig.load().isAutoCopyToClipboard();
        String label = (burst.jobLabel != null && !burst.jobLabel.isEmpty()) ? burst.jobLabel : currentJob;
        String jobIdSuffix = label.isEmpty() ? "" : " [Job " + label + "]";
        client.execute(() -> {
            if (recent) {
                // Same job re-flushed inside the window: one traceback split
                // across flushes (held text is already published, so append
                // only the new piece). No new prompt.
                if (lastError == null || lastError.isEmpty()) {
                    lastError = fullError;
                } else {
                    lastError = lastError + "\n" + fullError;
                    if (lastError.length() > MAX_COPIED_CHARS) {
                        lastError = lastError.substring(lastError.length() - MAX_COPIED_CHARS);
                    }
                }
                synchronized (burst) {
                    burst.heldError = null;
                }
                return;
            }
            if (!complete && !holdExpired) {
                // Burst still open: hold the prompt, publish the partial
                // text silently so copy/auto-copy track the burst live,
                // and re-arm to re-check when more lines arrive (or hold
                // expires).
                synchronized (burst) {
                    burst.heldError = combined;
                }
                lastError = combined;
                if (lastError.length() > MAX_COPIED_CHARS) {
                    lastError = lastError.substring(lastError.length() - MAX_COPIED_CHARS);
                }
                if (autoCopy) {
                    client.keyboardHandler.setClipboard(lastError);
                }
                synchronized (burst) {
                    burst.pendingSend = SCHEDULER.schedule(() -> flushError(burst), FLUSH_DELAY_MILLIS, TimeUnit.MILLISECONDS);
                }
                return;
            }
            // Finished burst (or hold expired): fresh prompt, fresh buffer.
            // Never merged across jobs.
            synchronized (burst) {
                burst.heldError = null;
                burst.burstStartTime = 0;
            }
            bursts.remove(burst.key, burst);
            lastError = combined;
            if (autoCopy) {
                client.keyboardHandler.setClipboard(lastError);
            }
            lastPromptByJob.put(jobKey, now);
            if (suppressPrompt) return;
            client.gui.getChat().addMessage(
                Component.literal("")
                    .append(Component.literal("Click ").withStyle(ChatFormatting.GOLD))
                    .append(Component.literal("here")
                        .withStyle(Style.EMPTY
                            .withColor(TextColor.fromRgb(0x5555FF))
                            .withUnderlined(true)
                            .withClickEvent(new ClickEvent.RunCommand(
                                mappingsMissing ? "install_mappings" : "minescriptcopy"
                            ))
                        )
                    )
                    .append(Component.literal(
                        mappingsMissing
                            ? " to install missing Minecraft mappings"
                            : jobIdSuffix + " to copy error to clipboard"
                    ).withStyle(ChatFormatting.GOLD))
            );
        });
    }

    // ---- Best-effort Minescript stderr-config probe -------------------------------------
    // The compile-time Minescript stubs expose no stderr-redirect API, and the mixin
    // must not shadow fields that may not exist. So: reflectively, once, look for a
    // *Config-typed field on the Job instance and a stderr redirect / ignore-pattern
    // field or getter on that config object. Any failure (or absence) leaves current
    // behavior unchanged. Resolved accessors are cached; cost is one scan per class.

    private record RedirectAccessor(Class<?> configClass, Field redirectField, Method redirectGetter,
                                    Field ignoreField, Method ignoreGetter) {
    }

    private static final Object PROBE_LOCK = new Object();
    private static volatile boolean redirectProbed = false;
    private static volatile RedirectAccessor redirectAccessor = null;

    private static boolean isSuppressedByMinescriptConfig(Object jobRef, String text) {
        if (jobRef == null) return false;
        try {
            RedirectAccessor acc = resolveRedirectAccessor(jobRef.getClass());
            if (acc == null) return false;
            Object config = findConfigObject(jobRef, acc.configClass());
            if (config == null) return false;

            Object redirect = acc.redirectField() != null
                ? acc.redirectField().get(config)
                : acc.redirectGetter() != null ? acc.redirectGetter().invoke(config) : null;
            if (redirect != null) {
                String v = redirect.toString().toUpperCase(java.util.Locale.ROOT);
                if (v.contains("LOG") || v.contains("NULL")) return true;
            }

            Object ignore = acc.ignoreField() != null
                ? acc.ignoreField().get(config)
                : acc.ignoreGetter() != null ? acc.ignoreGetter().invoke(config) : null;
            if (ignore != null) {
                String pat = ignore instanceof Pattern p ? p.pattern() : ignore.toString();
                if (pat != null && !pat.isBlank()) {
                    try {
                        return Pattern.compile(pat).matcher(text).find();
                    } catch (Exception badRegex) {
                        return text.contains(pat);
                    }
                }
            }
        } catch (Exception ignored) {
            // Probe is advisory only; never break error handling because of it.
        }
        return false;
    }

    private static RedirectAccessor resolveRedirectAccessor(Class<?> jobClass) {
        if (redirectProbed) return redirectAccessor;
        synchronized (PROBE_LOCK) {
            if (redirectProbed) return redirectAccessor;
            RedirectAccessor found = null;
            try {
                Class<?> configClass = findConfigClass(jobClass);
                if (configClass != null) {
                    Field redirectField = null, ignoreField = null;
                    Method redirectGetter = null, ignoreGetter = null;
                    for (Class<?> c = configClass; c != null && c != Object.class; c = c.getSuperclass()) {
                        for (Field f : c.getDeclaredFields()) {
                            String n = f.getName().toLowerCase(java.util.Locale.ROOT);
                            if (!n.contains("stderr")) continue;
                            try { f.setAccessible(true); } catch (Exception ignored) { continue; }
                            if (n.contains("ignore") && ignoreField == null) ignoreField = f;
                            else if ((n.contains("redirect") || n.contains("target") || n.equals("stderr"))
                                    && redirectField == null) redirectField = f;
                        }
                        for (Method m : c.getDeclaredMethods()) {
                            if (m.getParameterCount() != 0 || m.getReturnType() == void.class) continue;
                            String n = m.getName().toLowerCase(java.util.Locale.ROOT);
                            if (!n.contains("stderr")) continue;
                            try { m.setAccessible(true); } catch (Exception ignored) { continue; }
                            if (n.contains("ignore") && ignoreGetter == null) ignoreGetter = m;
                            else if ((n.contains("redirect") || n.contains("target")) && redirectGetter == null) redirectGetter = m;
                        }
                    }
                    if (redirectField != null || redirectGetter != null || ignoreField != null || ignoreGetter != null) {
                        found = new RedirectAccessor(configClass, redirectField, redirectGetter, ignoreField, ignoreGetter);
                    }
                }
            } catch (Exception ignored) {
                found = null;
            }
            redirectAccessor = found;
            redirectProbed = true;
            return found;
        }
    }

    private static Class<?> findConfigClass(Class<?> jobClass) {
        for (Class<?> c = jobClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getType().getSimpleName().contains("Config")) return f.getType();
            }
        }
        return null;
    }

    private static Object findConfigObject(Object jobRef, Class<?> configClass) {
        for (Class<?> c = jobRef.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!configClass.isAssignableFrom(f.getType())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(jobRef);
                    if (v != null) return v;
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    public static void shutdown() {
        SCHEDULER.shutdown();
    }
}
