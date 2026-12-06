package org.mobileagent.agent;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Background tasks for the agent: shell jobs and private headless agent runs.
 * Records live under .agent/tasks so the UI and the model can poll them after a
 * turn or an app restart. Running processes do not survive a process kill.
 */
final class TaskManager {
    private static final String TAG = "AgentTasks";
    private static final int MAX_RUNNING = 3;
    private static final long AGENT_TASK_LIMIT_MS = 15L * 60L * 1000L;

    static final class Record {
        String id = "";
        String kind = "agent";
        String status = "pending";
        String description = "";
        String prompt = "";
        String command = "";
        String conversationId = "";
        String outputFile = "";
        String error = "";
        String note = "";
        int progress;
        long createdAt;
        long startedAt;
        long endedAt;
        transient AgentEngine engine;
        transient Process process;
        transient boolean stopRequested;

        boolean running() {
            return "running".equals(status) || "stopping".equals(status);
        }
    }

    private final Context context;
    private final Workspace workspace;
    private final AppPrefs prefs;
    private final ConversationStore conversations;
    private final File dir;
    private final Map<String, Record> records = new LinkedHashMap<>();
    private final ExecutorService executor = Executors.newFixedThreadPool(MAX_RUNNING,
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "crlm-task");
                    t.setDaemon(true);
                    return t;
                }
            });

    TaskManager(Context context, Workspace workspace, AppPrefs prefs,
                ConversationStore conversations) {
        this.context = context;
        this.workspace = workspace;
        this.prefs = prefs;
        this.conversations = conversations;
        this.dir = new File(workspace.baseRoot(), ".agent/tasks");
        if (!dir.isDirectory()) dir.mkdirs();
        loadRecords();
    }

    synchronized String handle(JSONObject args, Conversation parent) {
        String action = args.optString("action", "").trim().toLowerCase(Locale.ROOT);
        if (action.isEmpty()) action = "list";
        switch (action) {
            case "create":
            case "start":
                return create(args, parent);
            case "list":
                return list(args.optString("status", ""));
            case "get":
            case "status":
                return detail(args.optString("id", ""));
            case "output":
                return output(args.optString("id", ""), args.optInt("max_chars", 8000));
            case "stop":
                return stop(args.optString("id", ""));
            case "update":
                return update(args);
            default:
                return error("Unknown task action. Use create/list/get/output/stop/update.");
        }
    }

    private synchronized String create(JSONObject args, Conversation parent) {
        String command = args.optString("command", "").trim();
        String prompt = args.optString("prompt", "").trim();
        String kind = args.optString("kind", command.isEmpty() ? "agent" : "shell")
                .trim().toLowerCase(Locale.ROOT);
        if (command.isEmpty() && prompt.isEmpty()) {
            return error("task create needs prompt (agent) or command (shell)");
        }
        if (runningCount() >= MAX_RUNNING) {
            return error("Too many background tasks are running (max " + MAX_RUNNING + ").");
        }
        Record r = new Record();
        r.id = "t-" + System.currentTimeMillis() + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        r.kind = kind;
        r.description = args.optString("description", "").trim();
        if (r.description.isEmpty()) {
            r.description = shorten(command.isEmpty() ? prompt : command, 80);
        }
        r.command = command;
        r.prompt = prompt;
        r.createdAt = System.currentTimeMillis();
        r.status = "running";
        File taskDir = new File(dir, r.id);
        taskDir.mkdirs();
        r.outputFile = new File(taskDir, "output.log").getAbsolutePath();
        writeOutput(r, "");
        records.put(r.id, r);
        persist(r);
        if ("shell".equals(kind) || !command.isEmpty()) {
            startShell(r, args.optInt("timeout_s", 600));
        } else {
            if (parent == null) {
                fail(r, "No parent conversation for an agent task");
            } else {
                startAgent(r, parent, args.optInt("max_steps", 8));
            }
        }
        return ok("Task " + r.id + " started (" + r.kind + "): " + r.description);
    }

    private void startShell(final Record r, int timeoutSeconds) {
        final long timeoutMs = Math.max(5L, Math.min(1800L, timeoutSeconds)) * 1000L;
        executor.execute(new Runnable() {
            @Override
            public void run() {
                synchronized (r) {
                    r.startedAt = System.currentTimeMillis();
                }
                ShellRunner.Result result = ShellRunner.run(context, workspace, r.command,
                        timeoutMs, null, new ShellRunner.ProcessSink() {
                            @Override
                            public void attach(Process process) {
                                synchronized (r) {
                                    r.process = process;
                                }
                            }
                        }, 0L);
                synchronized (r) {
                    r.endedAt = System.currentTimeMillis();
                    r.status = r.stopRequested ? "stopped"
                            : result.error != null || result.exitCode != 0 ? "failed" : "completed";
                    r.error = result.error == null ? "" : result.error;
                    r.process = null;
                }
                if (result.output != null && !result.output.isEmpty()) writeOutput(r, result.output);
                persist(r);
            }
        });
    }

    private void startAgent(final Record r, Conversation parent, int maxSteps) {
        try {
            Conversation bg = conversations.create(prefs, parent);
            bg.title = "BG · " + shorten(r.description, 60);
            bg.workspace = parent.workspace;
            bg.archived = true;
            conversations.save(bg);
            final AgentEngine engine = AgentEngine.forAutomation(context, bg);
            engine.taskToolsEnabled = false;
            r.engine = engine;
            r.conversationId = bg.id;
            if (!engine.startTask(r.prompt)) {
                fail(r, "Agent task did not start (model/key or task scope).");
                return;
            }
            persist(r);
            final long started = System.currentTimeMillis();
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    while (true) {
                        synchronized (r) {
                            if (r.stopRequested && engine.isRunning()) engine.requestStop();
                        }
                        if (!engine.isRunning()) break;
                        if (System.currentTimeMillis() - started > AGENT_TASK_LIMIT_MS) {
                            engine.requestStop();
                            break;
                        }
                        try {
                            Thread.sleep(500L);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    try { TimeUnit.MILLISECONDS.sleep(400L); }
                    catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                    String text = engine.lastAssistantText();
                    if (text.isEmpty()) text = engine.lastTaskError();
                    synchronized (r) {
                        r.endedAt = System.currentTimeMillis();
                        if (r.stopRequested) r.status = "stopped";
                        else if (engine.isPaused()) r.status = "paused";
                        else r.status = text.isEmpty() ? "failed" : "completed";
                        if (text.isEmpty() && r.error.isEmpty()) r.error = "Agent task produced no final text.";
                    }
                    if (!text.isEmpty()) writeOutput(r, text);
                    persist(r);
                }
            });
        } catch (Throwable e) {
            fail(r, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    private synchronized String list(String status) {
        List<Record> list = new ArrayList<>(records.values());
        Collections.sort(list, new Comparator<Record>() {
            @Override
            public int compare(Record a, Record b) {
                return Long.compare(b.createdAt, a.createdAt);
            }
        });
        StringBuilder out = new StringBuilder();
        int count = 0;
        for (Record r : list) {
            if (status != null && !status.isEmpty() && !status.equals(r.status)) continue;
            out.append(r.id).append(' ').append(r.kind).append(' ').append(r.status)
                    .append(' ').append(shorten(r.description, 100)).append('\n');
            if (++count >= 40) break;
        }
        return ok(count == 0 ? "No background tasks." : out.toString().trim());
    }

    private synchronized String detail(String id) {
        Record r = records.get(id == null ? "" : id.trim());
        if (r == null) return error("Unknown task: " + id);
        try {
            JSONObject o = toJson(r);
            o.put("output_chars", outputText(r, 100000).length());
            return ok(o.toString());
        } catch (Exception e) {
            return error("Task detail failed: " + e.getMessage());
        }
    }

    private synchronized String output(String id, int maxChars) {
        Record r = records.get(id == null ? "" : id.trim());
        if (r == null) return error("Unknown task: " + id);
        String text = outputText(r, Math.max(512, Math.min(20000, maxChars)));
        return ok(text.isEmpty() ? "(no output yet)" : text);
    }

    private synchronized String stop(String id) {
        Record r = records.get(id == null ? "" : id.trim());
        if (r == null) return error("Unknown task: " + id);
        r.stopRequested = true;
        if (r.engine != null) r.engine.requestStop();
        if (r.process != null) r.process.destroyForcibly();
        if (!r.running()) return ok("Task " + r.id + " already " + r.status);
        r.status = "stopping";
        persist(r);
        return ok("Stopping task " + r.id);
    }

    private synchronized String update(JSONObject args) {
        Record r = records.get(args.optString("id", "").trim());
        if (r == null) return error("Unknown task");
        String description = args.optString("description", "").trim();
        if (!description.isEmpty()) r.description = description;
        if (args.has("progress")) r.progress = Math.max(0, Math.min(100, args.optInt("progress", r.progress)));
        if (args.has("note")) r.note = args.optString("note", "");
        persist(r);
        return ok("Task " + r.id + " updated");
    }

    private int runningCount() {
        int count = 0;
        for (Record r : records.values()) if (r.running()) count++;
        return count;
    }

    private void fail(Record r, String error) {
        synchronized (r) {
            r.status = "failed";
            r.error = error == null ? "unknown error" : error;
            r.endedAt = System.currentTimeMillis();
        }
        persist(r);
    }

    private String outputText(Record r, int maxChars) {
        String text = "";
        File file = r.outputFile == null ? null : new File(r.outputFile);
        if (file != null && file.isFile()) {
            try {
                text = new String(readBytes(file, Math.max(1024, maxChars)), StandardCharsets.UTF_8);
            } catch (Exception ignored) {
            }
        }
        if (text.isEmpty() && r.engine != null) text = r.engine.lastAssistantText();
        if (text.length() > maxChars) text = text.substring(text.length() - maxChars);
        return text;
    }

    private void writeOutput(Record r, String text) {
        if (r.outputFile == null) return;
        try {
            File file = new File(r.outputFile);
            File parent = file.getParentFile();
            if (parent != null) parent.mkdirs();
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.w(TAG, "write task output failed", e);
        }
    }

    private void persist(Record r) {
        try {
            File file = new File(dir, r.id + ".json");
            File temp = new File(dir, r.id + ".json.tmp");
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(toJson(r).toString().getBytes(StandardCharsets.UTF_8));
            }
            if (file.exists()) file.delete();
            if (!temp.renameTo(file)) {
                temp.delete();
            }
        } catch (Exception e) {
            Log.w(TAG, "persist task failed", e);
        }
    }

    private JSONObject toJson(Record r) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", r.id);
        o.put("kind", r.kind);
        o.put("status", r.status);
        o.put("description", r.description);
        o.put("command", r.command);
        o.put("prompt", r.prompt);
        o.put("conversationId", r.conversationId);
        o.put("outputFile", r.outputFile);
        o.put("error", r.error);
        o.put("note", r.note);
        o.put("progress", r.progress);
        o.put("createdAt", r.createdAt);
        o.put("startedAt", r.startedAt);
        o.put("endedAt", r.endedAt);
        return o;
    }

    private void loadRecords() {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (!file.isFile() || !file.getName().endsWith(".json")) continue;
            try {
                JSONObject o = new JSONObject(new String(readBytes(file, 262144), StandardCharsets.UTF_8));
                Record r = new Record();
                r.id = o.optString("id", "");
                r.kind = o.optString("kind", "agent");
                r.status = o.optString("status", "interrupted");
                if (r.running()) r.status = "interrupted";
                r.description = o.optString("description", "");
                r.command = o.optString("command", "");
                r.prompt = o.optString("prompt", "");
                r.conversationId = o.optString("conversationId", "");
                r.outputFile = o.optString("outputFile", "");
                r.error = o.optString("error", "");
                r.note = o.optString("note", "");
                r.progress = o.optInt("progress", 0);
                r.createdAt = o.optLong("createdAt", 0L);
                r.startedAt = o.optLong("startedAt", 0L);
                r.endedAt = o.optLong("endedAt", 0L);
                if (!r.id.isEmpty()) records.put(r.id, r);
            } catch (Exception ignored) {
            }
        }
    }

    private static byte[] readBytes(File file, int max) throws Exception {
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1 && out.size() < max) {
                out.write(buffer, 0, Math.min(read, max - out.size()));
            }
            return out.toByteArray();
        }
    }

    private static String shorten(String text, int max) {
        String value = text == null ? "" : text.replace('\n', ' ').trim();
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }

    private static String ok(String text) {
        try {
            return new JSONObject().put("ok", true).put("status", "OK")
                    .put("result", text).toString();
        } catch (Exception e) {
            return "{\"ok\":true,\"result\":\"ok\"}";
        }
    }

    private static String error(String text) {
        try {
            return new JSONObject().put("ok", false).put("status", "ERROR")
                    .put("error", text).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"error\"}";
        }
    }
}