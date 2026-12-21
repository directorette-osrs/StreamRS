package io.streamrs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * Pins the wording of the plugin's status lines, diagnostics, dialog and errors, so that a rename or a move
 * cannot change what a player reads without anyone noticing. It reads the source: it shows that each sentence
 * is still written somewhere in the plugin, not when it is displayed.
 */
public class UiTextTest
{
    private static final Path GOLDEN = Path.of("src", "test", "resources", "golden", "ui-text.txt");
    private static final Pattern LITERAL = Pattern.compile("\"((?:[^\"\\\\\\n]|\\\\.)*)\"");
    // One-word connection states, which the space test below would miss.
    private static final Set<String> STATES = Set.of("offline", "retrying", "connecting", "connected");

    @Test
    public void playerFacingTextIsUnchanged() throws IOException
    {
        Set<String> found = new TreeSet<>();
        List<Path> sources;
        try (Stream<Path> files = Files.walk(Path.of("src", "main", "java")))
        {
            sources = files.filter(file -> file.toString().endsWith(".java")).collect(Collectors.toList());
        }
        for (Path source : sources)
        {
            Matcher matcher = LITERAL.matcher(Files.readString(source));
            while (matcher.find())
            {
                String text = matcher.group(1);
                if (text.contains(" ") || text.contains("\\n") || STATES.contains(text))
                {
                    found.add(text);
                }
            }
        }
        List<String> actual = new ArrayList<>(found);
        if (Boolean.getBoolean("streamrs.golden.update"))
        {
            Files.write(GOLDEN, actual, StandardCharsets.UTF_8);
        }
        assertEquals(String.join("\n", Files.readAllLines(GOLDEN)), String.join("\n", actual));
    }
}
