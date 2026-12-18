package link.sharedworld.sync;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The world's local-only rules: the built-in {@link LocalOnlyPaths} plus the
 * patterns in the world's own {@code sharedworld-ignore.txt}. The file lives in
 * the world folder and syncs with it, so every host applies the same rules.
 *
 * <p>One pattern per line, relative to the world folder; {@code #} starts a
 * comment. A trailing {@code /} matches a folder and everything in it,
 * {@code *} matches within one path segment and {@code **} across segments,
 * so {@code **}{@code /cache/} matches a {@code cache} folder at any depth.
 *
 * <p>World data can never be ignored: {@code level.dat}, region files, player
 * data, vanilla saved data and the ignore file itself. One wrong line must not
 * quietly stop a group's world from syncing.
 */
public final class WorldIgnoreRules {
    public static final String FILE_NAME = "sharedworld-ignore.txt";
    private static final Logger LOGGER = LoggerFactory.getLogger("sharedworld/ignore");
    private static final WorldIgnoreRules BUILT_IN = new WorldIgnoreRules(List.of());
    private static final Pattern VANILLA_SAVED_DATA = Pattern.compile("(^|.*/)data/[^/]+\\.dat");
    private static final List<String> PROTECTED_FOLDERS = List.of("playerdata/", "players/", "advancements/", "stats/");
    /** Paths a rule is checked against when loaded, to warn about rules that reach world data. */
    private static final List<String> PROTECTED_SAMPLES = List.of(
            "level.dat", "region/r.0.0.mca", "DIM-1/region/r.0.0.mca", "playerdata/x.dat", "data/raids.dat");

    private final List<Pattern> patterns;

    private WorldIgnoreRules(List<Pattern> patterns) {
        this.patterns = List.copyOf(patterns);
    }

    public static WorldIgnoreRules builtIn() {
        return BUILT_IN;
    }

    /** The rules for {@code worldDirectory}; built-in only when it has no ignore file. */
    public static WorldIgnoreRules load(Path worldDirectory) {
        Path file = worldDirectory.resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) {
            return BUILT_IN;
        }
        try {
            return parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException exception) {
            LOGGER.warn("SharedWorld could not read {}; using the built-in rules only", file, exception);
            return BUILT_IN;
        }
    }

    public static WorldIgnoreRules parse(String text) {
        List<Pattern> patterns = new ArrayList<>();
        for (String rawLine : text.split("\\R")) {
            String line = rawLine.strip().replace('\\', '/');
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            while (line.startsWith("/")) {
                line = line.substring(1);
            }
            if (line.isEmpty()) {
                continue;
            }
            Pattern pattern = compile(line);
            if (PROTECTED_SAMPLES.stream().anyMatch(sample -> pattern.matcher(sample).matches())) {
                LOGGER.warn("SharedWorld ignore rule '{}' reaches world data; world data always syncs", line);
            }
            patterns.add(pattern);
        }
        return patterns.isEmpty() ? BUILT_IN : new WorldIgnoreRules(patterns);
    }

    /** Both sets of rules: used when a download brings a newer ignore file. */
    public WorldIgnoreRules plus(WorldIgnoreRules other) {
        if (other.patterns.isEmpty()) {
            return this;
        }
        List<Pattern> combined = new ArrayList<>(this.patterns);
        combined.addAll(other.patterns);
        return new WorldIgnoreRules(combined);
    }

    /** {@code relativePath} is world-relative with {@code /} separators. */
    public boolean isLocalOnly(String relativePath) {
        if (LocalOnlyPaths.isLocalOnly(relativePath)) {
            return true;
        }
        if (this.patterns.isEmpty() || isProtected(relativePath)) {
            return false;
        }
        for (Pattern pattern : this.patterns) {
            if (pattern.matcher(relativePath).matches()) {
                return true;
            }
        }
        return false;
    }

    public boolean isLocalOnly(Path worldDirectory, Path file) {
        return isLocalOnly(worldDirectory.relativize(file).toString().replace('\\', '/'));
    }

    static boolean isProtected(String relativePath) {
        if (FILE_NAME.equals(relativePath) || "level.dat".equals(relativePath) || relativePath.endsWith(".mca")) {
            return true;
        }
        for (String folder : PROTECTED_FOLDERS) {
            if (relativePath.startsWith(folder)) {
                return true;
            }
        }
        return VANILLA_SAVED_DATA.matcher(relativePath).matches();
    }

    private static Pattern compile(String rule) {
        boolean folder = rule.endsWith("/");
        String body = folder ? rule.substring(0, rule.length() - 1) : rule;
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '*') {
                if (i + 1 < body.length() && body.charAt(i + 1) == '*') {
                    // "**/" also matches no folder at all.
                    if (i + 2 < body.length() && body.charAt(i + 2) == '/') {
                        regex.append("(?:.*/)?");
                        i += 2;
                    } else {
                        regex.append(".*");
                        i++;
                    }
                } else {
                    regex.append("[^/]*");
                }
            } else if (c == '?') {
                regex.append("[^/]");
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        if (folder) {
            regex.append("/.*");
        }
        return Pattern.compile(regex.toString());
    }
}
