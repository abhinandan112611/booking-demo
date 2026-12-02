package booking.railway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Step 13b: the login/register pages check input in the browser (static/js/adds-auth.js). Those rules must be the
 * server's rules exactly, so this test compares the JavaScript patterns and limits with AuthService (no database).
 * If someone changes a rule on one side only, this fails.
 */
class AuthFormRulesParityTest {

    private static String js;
    private static String javaSource;

    @BeforeAll
    static void load() throws Exception {
        js = Files.readString(Path.of("src/main/resources/static/js/adds-auth.js"), StandardCharsets.UTF_8);
        javaSource = Files.readString(Path.of("src/main/java/booking/railway/AuthService.java"), StandardCharsets.UTF_8);
    }

    private static String serverPattern(String field) throws Exception {
        Field f = AuthService.class.getDeclaredField(field);
        f.setAccessible(true);
        return ((Pattern) f.get(null)).pattern();
    }

    /** The source text of a JS regex literal declared as "const NAME = /.../;". */
    private static String jsRegex(String constName) {
        Matcher m = Pattern.compile("const " + constName + " = /(.+)/;").matcher(js);
        assertTrue(m.find(), "adds-auth.js declares const " + constName + " as a regex literal");
        return m.group(1);
    }

    private static int jsNumber(String constName) {
        Matcher m = Pattern.compile("const " + constName + " = (\\d+);").matcher(js);
        assertTrue(m.find(), "adds-auth.js declares const " + constName);
        return Integer.parseInt(m.group(1));
    }

    @Test
    void emailPatternIsTheServers() throws Exception {
        assertEquals(serverPattern("EMAIL"), jsRegex("EMAIL"));
    }

    @Test
    void namePatternIsTheServers() throws Exception {
        assertEquals(serverPattern("NAME"), jsRegex("NAME"));
    }

    @Test
    void mobilePatternIsTheServers() throws Exception {
        assertEquals(serverPattern("MOBILE"), jsRegex("MOBILE"));
    }

    @Test
    void lengthLimitsAreTheServers() {
        assertEquals(60, jsNumber("NAME_MAX"));
        assertTrue(javaSource.contains("n.length() > 60"), "server name limit is still 60");
        assertEquals(254, jsNumber("EMAIL_MAX"));
        assertTrue(javaSource.contains("e.length() > 254"), "server register email limit is still 254");
        assertEquals(8, jsNumber("PASSWORD_MIN"));
        assertTrue(javaSource.contains("password.length() < 8"), "server password minimum is still 8");
        assertEquals(72, jsNumber("PASSWORD_MAX_BYTES"));
        assertTrue(javaSource.contains("password.getBytes(StandardCharsets.UTF_8).length > 72"),
                "server password maximum is still 72 UTF-8 bytes");
    }

    @Test
    void sameRegexVerdictsOnSampleInputs() throws Exception {
        // JS and Java regex syntax agree for these patterns; spot-check the server patterns on the cases the
        // browser run (evidence/step13b-*) also sends to both sides.
        Pattern email = Pattern.compile(serverPattern("EMAIL"));
        Pattern name = Pattern.compile(serverPattern("NAME"));
        assertTrue(email.matcher("asha.rao+1@example.co.in").matches());
        assertTrue(!email.matcher("asha@localhost").matches());
        assertTrue(!email.matcher("asha rao@example.com").matches());
        assertTrue(name.matcher("Asha Rao").matches());
        assertTrue(!name.matcher("Asha  Rao").matches());
        assertTrue(!name.matcher("O'Brien").matches());
        assertTrue(!name.matcher("Asha R.").matches());
    }
}
