package dev.glten;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The terminal page is the half of the UI contract the compiler cannot check:
 * MainActivity calls into it by name through evaluateJavascript, so a rename on
 * either side leaves a terminal that silently stops updating.
 */
public class TerminalPageTest {

    private static final File PAGE = new File("src/main/assets/terminal/index.html");
    private static final File ACTIVITY = new File("src/main/java/dev/glten/MainActivity.java");

    private static String read(File file) throws Exception {
        assertTrue(file + " is missing", file.isFile());
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void definesEveryHookTheActivityCalls() throws Exception {
        String page = read(PAGE);
        Matcher calls = Pattern.compile("window\\.(ps[A-Za-z]+)\\(").matcher(read(ACTIVITY));
        int found = 0;
        while (calls.find()) {
            found++;
            String hook = calls.group(1);
            assertTrue(hook + " is called by MainActivity but not defined by the terminal page",
                    page.contains("window." + hook + " = function"));
        }
        assertTrue("MainActivity no longer calls any terminal hook", found > 0);
    }

    @Test
    public void reportsItsSizeBackSoTheSessionCanStart() throws Exception {
        String page = read(PAGE);
        assertTrue("the page must call bridge.onReady, or no session is ever started",
                page.contains("bridge.onReady("));
        assertTrue("resuming must resize before it paints",
                page.contains("window.psResume") && page.contains("term.refresh("));
    }
}
