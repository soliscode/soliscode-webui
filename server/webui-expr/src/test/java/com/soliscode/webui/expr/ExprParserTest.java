package com.soliscode.webui.expr;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Parser edge cases beyond the shared grammar fixture — concentrated on the places a Java port can
 * silently diverge from the TypeScript original (ADR-0019 B5b-2). The shared vectors pin the grammar; these
 * pin the porting hazards.
 */
class ExprParserTest {

    private static void accepts(final String src) {
        ExprParser.check(src);
        assertTrue(ExprParser.isValid(src), src);
    }

    private static ExprParseException rejects(final String src) {
        assertFalse(ExprParser.isValid(src), src);
        return assertThrows(ExprParseException.class, () -> ExprParser.check(src));
    }

    @Nested
    class Whitespace {

        /**
         * ECMAScript {@code \s} — what the TS tokenizer skips. NBSP/NNBSP/BOM are whitespace to JS but NOT
         * to {@link Character#isWhitespace}, so a port delegating to the JDK would reject these.
         */
        @Test
        void skipsTheEcmascriptWhitespaceSetIncludingNbspAndBom() {
            accepts("1 + 2");   // NBSP
            accepts("1 + 2");   // narrow NBSP
            accepts("1﻿+﻿2");   // BOM / zero-width no-break space
            accepts("1 + 　2"); // em space, ideographic space
            accepts("1 + 2");   // line separator, paragraph separator
            accepts("1+2");   // vertical tab, form feed
        }

        /**
         * Conversely, the C1/file-separator controls U+001C–U+001F ARE whitespace to
         * {@link Character#isWhitespace} but not to JS, so they must remain a parse error here.
         */
        @Test
        void rejectsControlsThatOnlyTheJdkConsidersWhitespace() {
            for (char ch = ''; ch <= ''; ch += 1) {
                rejects("1 " + ch + " 2");
            }
        }
    }

    /**
     * {@link ExprParser#isBlank} must judge blankness the way JS {@code trim()} does. Java's own
     * {@code trim()}/{@code isBlank()} disagree with JS in OPPOSITE directions, and a caller that treats
     * blank as "absent" (an action guard) would drift either loose or strict depending on which it used.
     */
    @Nested
    class BlankJudgedAsJavaScriptWould {

        @Test
        void treatsTheEcmascriptWhitespaceSetAsBlankUnlikeJavaTrim() {
            // NBSP / NNBSP / BOM: JS trims these to empty, Java's trim() does NOT. A guard of just these
            // is "absent" to the client, so it must be blank here too or valid metadata gets rejected.
            for (final String s : new String[] {" ", " ", "﻿", " ", "　",
                                                " ", " ", " ", " "}) {
                assertTrue(ExprParser.isBlank(s), "expected blank: U+" + Integer.toHexString(s.charAt(0)));
                assertFalse(s.trim().isEmpty(), "precondition: Java trim() does not strip this");
            }
        }

        @Test
        void doesNotTreatTheFileSeparatorControlsAsBlankUnlikeJavaTrim() {
            // U+001C–U+001F: Java's trim() strips these, JS does NOT — the client fails to parse such a
            // guard and DROPS the action, so treating them as blank here would be a silent-drop divergence.
            for (char ch = ''; ch <= ''; ch += 1) {
                final String s = String.valueOf(ch);
                assertFalse(ExprParser.isBlank(s), "expected NOT blank: U+" + Integer.toHexString(ch));
                assertTrue(s.trim().isEmpty(), "precondition: Java trim() strips this");
                rejects(s); // and it does not parse, so the guard is an error rather than "absent"
            }
        }

        @Test
        void emptyAndOrdinaryWhitespaceAreBlank() {
            assertTrue(ExprParser.isBlank(""));
            assertTrue(ExprParser.isBlank("   "));
            assertTrue(ExprParser.isBlank("\t\n\r "));
            assertFalse(ExprParser.isBlank("a"));
            assertFalse(ExprParser.isBlank(" a "));
        }
    }

    @Nested
    class NumericLiterals {

        @Test
        void acceptsTheJsNumberShapesAtBothEnds() {
            accepts(".5");      // leading-dot float
            accepts("1.");      // trailing-dot float
            accepts("0.5 + .5");
        }

        @Test
        void aBareDotIsTheMemberOperatorNotANumber() {
            accepts("row.qty");
            rejects(".");
        }

        @Test
        void rejectsMoreThanOneDecimalPoint() {
            final ExprParseException e = rejects("1.2.3");
            assertEquals(0, e.position());
        }
    }

    @Nested
    class StringEscapes {

        @Test
        void onlyNAndTAreSpecialEveryOtherEscapeKeepsTheCharacter() {
            accepts("\"a\\nb\"");
            accepts("\"a\\tb\"");
            accepts("\"a\\\\b\"");  // \\ → a literal backslash, string still closes
            accepts("\"a\\qb\"");   // unknown escape → literal q
        }

        /** An escaped quote keeps the string OPEN — escape handling decides accept/reject, not just value. */
        @Test
        void anEscapedQuoteDoesNotCloseTheString() {
            accepts("\"a\\\"b\"");
            rejects("\"a\\\"b");     // the escaped quote can't close it → unterminated
        }

        @Test
        void aTrailingBackslashConsumesTheCloserAndLeavesItUnterminated() {
            rejects("\"abc\\");
        }

        @Test
        void singleAndDoubleQuotesBothDelimit() {
            accepts("'a' + \"b\"");
            accepts("'it \\'s'");
            rejects("'mismatched\"");
        }
    }

    @Nested
    class HasArgument {

        @Test
        void acceptsMemberAndIndexArguments() {
            accepts("has(row.qty)");
            accepts("has(row[\"qty\"])");
            accepts("has(a.b.c)");
        }

        /**
         * A group produces no AST node of its own in the TS parser — it returns the INNER node — so a
         * parenthesised member argument is still a member and is accepted.
         */
        @Test
        void acceptsAGroupedMemberArgument() {
            accepts("has((row.qty))");
            accepts("has(((row.qty)))");
        }

        /**
         * A member access ON a call result is still a member node, so it is accepted. This is the case a
         * token-span heuristic gets wrong (the `.` sits after the call's closing paren).
         */
        @Test
        void acceptsAMemberAccessOnACallResult() {
            accepts("has(size(a).x)");
        }

        @Test
        void rejectsNonAccessArguments() {
            rejects("has(5)");
            rejects("has(a)");           // a bare ident is not a member/index
            rejects("has(a.b == 1)");    // roots at the binary
            rejects("has(!a.b)");        // roots at the unary
            rejects("has([1, 2])");      // roots at the list
            rejects("has(size(a))");     // roots at the call
        }

        @Test
        void arityIsExactlyOneForBothFunctions() {
            rejects("has()");
            rejects("has(a.b, c.d)");
            rejects("size()");
            rejects("size(1, 2)");
            accepts("size(a)");
        }
    }

    @Nested
    class Bounds {

        @Test
        void rejectsSourceOverTheLengthCap() {
            rejects("x".repeat(2001));
            accepts("1" + " + 1".repeat(399)); // comfortably under 2000 chars
        }

        @Test
        void rejectsPathologicalNesting() {
            rejects("(".repeat(200) + "1" + ")".repeat(200));
        }

        /** The depth budget is spent per precedence level, so modest nesting must still parse. */
        @Test
        void acceptsModestNesting() {
            accepts("((((1 + 2))))");
            accepts("a.b[c.d[0]] + size(e.f)");
        }
    }

    @Nested
    class Structure {

        @Test
        void acceptsTheGuardShapesTheShippedMetadataUses() {
            accepts("selection.count == 1");
            accepts("selection.count >= 1");
            accepts("panel.id == \"panel.prices\"");
            accepts("row.symbol");
            accepts("!row.done && selection.count in [1, 2, 3]");
            accepts("size(selection.keys) > 0");
        }

        @Test
        void rejectsUnknownFunctionsAndDanglingOperators() {
            rejects("bar(1)");
            rejects("1 +");
            rejects("1 2");
            rejects("row.");
            rejects("row.[0]");
            rejects("(1");
            rejects("[1, 2");
            rejects("1 @ 2");
            rejects("");
        }

        /** An empty/blank source is a parse error here; the CALLER decides whether blank means "absent". */
        @Test
        void blankSourceIsAParseError() {
            rejects("");
            rejects("   ");
        }

        @Test
        void reportsThePositionOfTheOffendingCharacter() {
            assertEquals(4, rejects("1 + @").position());
        }
    }
}
