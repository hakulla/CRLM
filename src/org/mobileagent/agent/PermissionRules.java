package org.mobileagent.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Defence-in-depth path/command rules for agent tools. Built-in credential
 * patterns cannot be overridden by the workspace file; the file can only add
 * more restrictions (or broaden normal paths outside the built-in list).
 */
final class PermissionRules {
    static final String CONFIG_PATH = ".agent/permissions.json";

    private final Workspace workspace;
    private final boolean enabled;
    private final List<String> pathDeny = new ArrayList<>();
    private final List<String> pathAllow = new ArrayList<>();
    private final List<String> commandDeny = new ArrayList<>();
    private final List<String> commandAllow = new ArrayList<>();

    private PermissionRules(Workspace workspace) {
        this.workspace = workspace;
        JSONObject root = readConfig();
        enabled = root == null || root.optBoolean("enabled", true);
        readList(root, "path_deny", pathDeny);
        readList(root, "path_allow", pathAllow);
        readList(root, "command_deny", commandDeny);
        readList(root, "command_allow", commandAllow);
    }

    static String check(Workspace workspace, String tool, JSONObject args) {
        if (workspace == null || args == null) return null;
        PermissionRules rules = new PermissionRules(workspace);
        String name = tool == null ? "" : tool;
        String path = args.optString("path", "").trim();
        String from = args.optString("from", "").trim();
        String to = args.optString("to", "").trim();
        String command = args.optString("command", "").trim();
        String prompt = args.optString("prompt", "").trim();
        boolean write = !("inspect".equals(name) || "read_file".equals(name)
                || "list_files".equals(name) || "glob".equals(name)
                || "grep".equals(name) || "view_image".equals(name)
                || "repo_search".equals(name) || "repo_map".equals(name)
                || "list_checkpoints".equals(name) || "repo_index".equals(name));
        if (!path.isEmpty()) {
            String error = rules.checkPath(path, write);
            if (error != null) return error;
        }
        if (!from.isEmpty()) {
            String error = rules.checkPath(from, true);
            if (error != null) return error;
        }
        if (!to.isEmpty()) {
            String error = rules.checkPath(to, true);
            if (error != null) return error;
        }
        if (!command.isEmpty()) {
            String error = rules.checkCommand(command);
            if (error != null) return error;
        }
        if (!prompt.isEmpty() && "task".equals(name)) {
            String error = rules.checkCommand(prompt);
            if (error != null) return error;
        }
        if ("apply_patch".equals(name)) {
            String patch = args.optString("patch", "");
            for (String line : patch.split("\n")) {
                if (line.startsWith("+++ ") || line.startsWith("--- ")) {
                    String p = line.substring(4).trim();
                    int tab = p.indexOf('\t');
                    if (tab >= 0) p = p.substring(0, tab);
                    if (!p.isEmpty() && !"/dev/null".equals(p)) {
                        String error = rules.checkPath(p, true);
                        if (error != null) return error;
                    }
                }
            }
        }
        return null;
    }

    private String checkPath(String rawPath, boolean write) {
        String path = normalize(rawPath);
        if (path.isEmpty() || CONFIG_PATH.equals(path)) return null;
        String baseName = path.substring(path.lastIndexOf('/') + 1);
        if (builtInSensitive(path, baseName)) {
            return "Permission denied: " + rawPath + " is a protected credential/key path.";
        }
        if (!enabled) return null;
        if (!pathAllow.isEmpty() && !matchesAny(pathAllow, path)) {
            return "Permission denied by path allowlist: " + rawPath;
        }
        if (matchesAny(pathDeny, path)) {
            return "Permission denied by path deny rule: " + rawPath;
        }
        return null;
    }

    private String checkCommand(String command) {
        String lower = command.toLowerCase(Locale.ROOT);
        if (lower.matches(".*(^|[\\s/])\\.env([\\s|;&]|$).*")
                || lower.contains(".keystore") || lower.contains(".jks")
                || lower.contains(".p12") || lower.contains(".pfx")
                || lower.contains("id_rsa") || lower.contains("id_ed25519")
                || lower.contains(".ssh/") || lower.contains(".aws/")
                || lower.contains(".gnupg/") || lower.contains("credentials.json")
                || lower.matches(".*rm\\s+-rf\\s+/(\\s|$).*")
                || lower.matches(".*mkfs(\\s|$).*")
                || lower.matches(".*dd\\s+if=.*of=/dev/.*")) {
            return "Permission denied: command touches a protected credential/destructive path.";
        }
        if (!enabled) return null;
        if (!commandAllow.isEmpty() && !matchesAny(commandAllow, lower)) {
            return "Permission denied by command allowlist.";
        }
        for (String pattern : commandDeny) {
            if (glob(pattern.toLowerCase(Locale.ROOT), lower)) {
                return "Permission denied by command rule: " + pattern;
            }
        }
        return null;
    }

    private static boolean builtInSensitive(String path, String name) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (name.startsWith(".env") || name.equals(".git-credentials")
                || name.equals(".netrc") || name.equals("credentials.json")
                || name.endsWith(".keystore") || name.endsWith(".jks")
                || name.endsWith(".p12") || name.endsWith(".pfx")
                || name.endsWith(".pem") || name.endsWith(".key")
                || name.equals("id_rsa") || name.equals("id_ed25519")
                || name.startsWith("id_rsa.") || name.startsWith("id_ed25519.")) {
            return true;
        }
        return lower.contains("/.ssh/") || lower.contains("/.aws/")
                || lower.contains("/.gnupg/") || lower.contains("/.kube/")
                || lower.contains("/.docker/") || lower.contains("/.config/gcloud/")
                || lower.contains("/.azure/") || lower.contains("/.config/openharness/");
    }

    private static boolean matchesAny(List<String> patterns, String value) {
        for (String pattern : patterns) {
            if (glob(pattern.toLowerCase(Locale.ROOT), value.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    private static boolean glob(String pattern, String value) {
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                if (i + 1 < pattern.length() && pattern.charAt(i + 1) == '*') {
                    regex.append(".*");
                    i++;
                } else {
                    regex.append("[^/]*");
                }
            } else if (c == '?') {
                regex.append('.');
            } else {
                if ("\\.[]{}()+-^$|".indexOf(c) >= 0) regex.append('\\');
                regex.append(c);
            }
        }
        regex.append('$');
        try {
            return Pattern.compile(regex.toString()).matcher(value).matches();
        } catch (Exception e) {
            return false;
        }
    }

    private static String normalize(String path) {
        String value = path == null ? "" : path.replace('\\', '/').trim();
        while (value.startsWith("./")) value = value.substring(2);
        while (value.startsWith("/")) value = value.substring(1);
        return value;
    }

    private static void readList(JSONObject root, String key, List<String> out) {
        if (root == null) return;
        JSONArray array = root.optJSONArray(key);
        if (array == null) return;
        for (int i = 0; i < array.length(); i++) {
            String value = array.optString(i, "").trim();
            if (!value.isEmpty()) out.add(value);
        }
    }

    private JSONObject readConfig() {
        try {
            File file = workspace.resolve(CONFIG_PATH);
            if (!file.isFile()) return null;
            try (FileInputStream in = new FileInputStream(file);
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int read;
                while ((read = in.read(buffer)) != -1 && out.size() < 65536) {
                    out.write(buffer, 0, read);
                }
                return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            return null;
        }
    }
}