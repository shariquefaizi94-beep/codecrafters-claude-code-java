import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SkillsTest {
    private static String render(String body, String args) {
        String text = new Skills.Skill("s", "s", "", "", body).render(args);
        return text.substring(text.indexOf("\n\n") + 2);
    }

    @Test
    void userTextIsNotTreatedAsAPlaceholder() {
        assertEquals("Do: refund the $5 fee", render("Do: $ARGUMENTS", "refund the $5 fee"));
        assertEquals("$1 b", render("$0 $1", "$1 b"));
    }

    @Test
    void fillsEveryPlaceholderForm() {
        assertEquals("a b|b|a|", render("$ARGUMENTS|$ARGUMENTS[1]|$0|$9", "a b"));
        assertEquals("[]", render("[$99999999999]", "a"));
    }
}
