package com.godot.game;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Only retain allowlisted identifiers from this process, never a log tail or chat text. */
final class GameHangContext {
    private static final String MOBILE = "I DOTNET [STS2Mobile] ";
    private static final String GAME = "I godot [INFO] ";
    private static final Pattern MOD = Pattern.compile(
            "\\{\"id\":\"([a-zA-Z0-9_.-]{1,96})\",\"version\":(?:\"([a-zA-Z0-9.+_-]{1,40})\"|null),\"state\":\"Loaded\",\"registered\":true,");
    private static final Pattern ROOM = Pattern.compile(
            "Creating NCombatRoom with mode=([a-zA-Z]{1,32}) encounter=([A-Z0-9_]{1,128})\\.");
    private final Map<String, String> loaded = new LinkedHashMap<>();
    private String scene = "unknown";
    private String encounter, lastMod;
    private boolean preloading;
    private boolean warming;

    // Called only by the collector, not the game thread. Most messages need no allocation.
    void observe(String line) {
        if (line.startsWith(MOBILE)) {
            int offset = MOBILE.length();
            if (line.startsWith("[ModLoad] ", offset)) {
                Matcher match = MOD.matcher(line).region(offset + "[ModLoad] ".length(), line.length());
                if (match.lookingAt()) {
                    synchronized (this) {
                        if (loaded.size() < 128) loaded.put(match.group(1), match.group(2));
                    }
                }
            } else if (line.startsWith("Android safe preload scheduled", offset)) {
                synchronized (this) { warming = true; }
            } else if (line.startsWith("[Startup] Resource stats (android safe preload ", offset)
                    || line.startsWith("Android safe preload failed", offset)
                    || line.startsWith("Idle pacing: NMainMenu capped", offset)) {
                synchronized (this) { warming = false; }
            }
        } else if (line.startsWith(GAME)) {
            gameMessage(line);
        }
    }

    private synchronized void gameMessage(String line) {
        int offset = GAME.length();
        if (line.startsWith("Creating NCombatRoom ", offset)) {
            Matcher match = ROOM.matcher(line).region(offset, line.length());
            if (!match.lookingAt()) return;
            scene = match.group(1);
            encounter = match.group(2);
            lastMod = null;
            preloading = warming = false;
        } else if (line.startsWith("[Startup] Time to main menu", offset)) {
            scene = "menu";
            encounter = lastMod = null;
            preloading = false;
        } else if (line.startsWith("Preloading '", offset)) {
            if (line.contains("' assets...")) preloading = true;
            else if (line.contains("' Complete:")) preloading = false;
        } else if (line.startsWith("Continuing ", offset) || line.contains(" fought ENCOUNTER.")) {
            scene = "run";
            encounter = lastMod = null;
        } else if (!loaded.isEmpty() && line.startsWith("[", offset)) {
            int end = line.indexOf(']', offset + 1);
            if (end > offset && end - offset <= 97) {
                String tag = line.substring(offset + 1, end);
                if (loaded.containsKey(tag)) lastMod = tag;
            }
        }
    }

    synchronized boolean loading() { return preloading || warming; }

    synchronized String snapshot() {
        StringBuilder text = new StringBuilder("\n[Last observed game log markers; not a stack or attribution]\n");
        text.append("scene=").append(scene).append(" loading=").append(loading()).append('\n');
        if (encounter != null) text.append("encounter=").append(encounter).append('\n');
        if (lastMod != null) text.append("last_loaded_mod_tag=").append(lastMod).append('\n');
        text.append("observed_loaded_mods=").append(loaded.size()).append('\n');
        loaded.forEach((id, version) -> {
            text.append("mod=").append(id);
            if (version != null) text.append(" version=").append(version);
            text.append('\n');
        });
        return text.toString();
    }
}
