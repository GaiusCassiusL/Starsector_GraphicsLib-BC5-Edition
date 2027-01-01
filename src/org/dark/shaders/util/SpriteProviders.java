package org.dark.shaders.util;

import com.fs.starfarer.api.ModSpecAPI;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Tracks ordered sprite owners so unrelated mod changes can reuse cached normal maps. */
final class SpriteProviders {
    private final List<Root> roots;
    private final String game;
    private final String originalSnapshot;
    private final Set<String> oldRoots = new HashSet<>();
    private final Map<String, String> before = new HashMap<>();
    private final Map<String, String> after = new HashMap<>();
    private final Map<String, List<Root>> candidates = new HashMap<>();
    private final Map<String, Integer> order = new HashMap<>();
    private final Set<String> decided = new HashSet<>();
    private boolean valid;
    private boolean same;
    boolean migrating;
    private int checked;
    private int reused;
    private int probes;

    private static String hash(String value) {
        return Base64.getEncoder().encodeToString(BC5Cache.fingerprint(value));
    }

    static SpriteProviders open(List<ModSpecAPI> mods, String game, BC5Cache.Index index) throws IOException {
        ArrayList<Root> roots = new ArrayList<>();
        HashSet<String> ids = new HashSet<>();
        for (ModSpecAPI mod : mods) {
            if (!ids.add(mod.getId())) {
                throw new IOException("Duplicate mod ID");
            }
            Set<String> overrides = mod.getFullOverrides();
            String version = String.valueOf(mod.getVersion()) + "|" + (overrides == null ? "" : new TreeSet<>(overrides).toString());
            roots.add(new Root(mod.getId(), version, mod.getPath()));
        }
        return new SpriteProviders(roots, game, index.providerSnapshot());
    }

    SpriteProviders(List<Root> roots, String game, String snapshot) {
        this.roots = roots;
        this.game = game;
        this.originalSnapshot = snapshot;
        for (int i = 0; i < roots.size(); ++i) {
            this.order.put(roots.get(i).key, i);
        }
        if (snapshot != null) {
            try {
                JSONObject data = new JSONObject(snapshot);
                if (data.getInt("schema") == 1 && game.equals(data.getString("game"))) {

                    JSONArray mods = data.getJSONArray("mods");
                    this.same = mods.length() == roots.size();
                    for (int i = 0; i < mods.length(); ++i) {
                        String key = mods.getString(i);
                        this.oldRoots.add(key);
                        this.same = this.same && roots.get(i).key.equals(key);
                    }
                    JSONObject paths = data.getJSONObject("paths");
                    java.util.Iterator<?> keys = paths.keys();
                    while (keys.hasNext()) {
                        String path = (String) keys.next();
                        this.before.put(path, paths.getString(path));
                    }
                    this.valid = true;
                }
            }
            catch (RuntimeException | JSONException throwable) {
                this.oldRoots.clear();
                this.before.clear();
                this.valid = false;
                this.same = false;
            }
        }
        ArrayList<Root> added = new ArrayList<>();
        for (Root root : roots) {
            if (this.oldRoots.contains(root.key)) continue;
            added.add(root);
        }
        this.candidates.put("", added);
    }

    private List<Root> candidates(String directory) throws IOException {
        List<Root> cached = this.candidates.get(directory);
        if (cached != null) {
            return cached;
        }
        String parent = directory.substring(0, directory.lastIndexOf('/', directory.length() - 2) + 1);
        ArrayList<Root> matches = new ArrayList<>();
        for (Root root : this.candidates(parent)) {
            ++this.probes;
            if (!SandboxFileIO.isDirectory(root.path + directory)) continue;
            matches.add(root);
        }
        this.candidates.put(directory, matches);
        return matches;
    }

    boolean reuse(String sprite) {
        String path = sprite.replace('\\', '/');
        if (path.startsWith("/") || path.contains(":") || path.contains("//") || path.startsWith("./") || path.contains("/./") || path.contains("../") || path.length() > 1024 || path.isEmpty()) {
            return false;
        }
        if (!this.decided.add(path)) {
            return this.after.containsKey(path) && (this.migrating || this.after.get(path).equals(this.before.get(path)));
        }
        String previous = this.before.get(path);
        if (this.same && previous != null) {
            this.after.put(path, previous);
            ++this.reused;
            return true;
        }
        try {
            ArrayList<String> current = new ArrayList<>();
            if (previous != null && !previous.isEmpty()) {
                for (String key : previous.split(",")) {
                    if (!this.order.containsKey(key)) continue;
                    current.add(key);
                }
            }
            List<Root> possible = previous == null && !this.oldRoots.isEmpty() ? this.roots : this.candidates(path.substring(0, path.lastIndexOf('/') + 1));
            for (Root root : possible) {
                ++this.probes;
                if (!SandboxFileIO.isFile(root.path + path)) continue;
                current.add(root.key);
            }
            current.sort(Comparator.comparingInt(this.order::get));
            String owners = String.join(",", current);
            this.after.put(path, owners);
            if (this.migrating || this.valid && owners.equals(previous)) {
                ++this.reused;
                return true;
            }
        }
        catch (IOException | RuntimeException exception) {
            // Unreadable providers require source validation.
        }
        ++this.checked;
        return false;
    }

    String encode() throws JSONException {
        if (same && valid && after.equals(before)) {
            return originalSnapshot;
        }
        JSONObject data = new JSONObject();
        JSONObject paths = new JSONObject();
        JSONArray mods = new JSONArray();
        for (Root root : this.roots) {
            mods.put(root.key);
        }
        for (Map.Entry<String, String> entry : this.after.entrySet()) {
            paths.put(entry.getKey(), entry.getValue());
        }
        data.put("schema", 1);
        data.put("game", this.game);
        data.put("mods", mods);
        data.put("paths", paths);
        return data.toString();
    }

    String summary() {
        return "BC5 providers: " + (this.migrating ? "migration" : (this.same ? "unchanged" : (this.valid ? "incremental" : "initial validation"))) + ", eligible=" + this.reused + ", validate=" + this.checked + ", filesystem probes=" + this.probes;
    }

    static final class Root {
        final String key;
        final String path;

        Root(String id, String version, String directory) throws IOException {
            if (id == null || id.isEmpty() || directory == null || directory.isEmpty() || !SandboxFileIO.isDirectory(directory)) {
                throw new IOException("Unavailable mod root: " + id);
            }
            this.path = directory.replace('\\', '/') + "/";
            this.key = SpriteProviders.hash(id.length() + ":" + id + ":" + version.length() + ":" + version + ":" + this.path);
        }
    }
}
