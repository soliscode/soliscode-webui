/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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
     * {@link ExprParser#trim} must strip exactly what JS {@code trim()} strips. Java's own
     * {@code trim()}/{@code strip()} disagree with JS in OPPOSITE directions, and a caller that treats a
     * blank guard as "absent" would drift either loose or strict depending on which it used.
     */
    @Nested
    class TrimmedAsJavaScriptWould {

        @Test
        void stripsTheEcmascriptWhitespaceSetUnlikeJavaTrim() {
            // NBSP / NNBSP / BOM / the Zs run: JS strips these, Java's trim() does NOT. A guard of only
            // these is "absent" to the client, so it must trim to empty here or valid metadata is rejected.
            for (final int cp : new int[] {0xa0, 0x202f, 0xfeff, 0x1680, 0x2000, 0x2009, 0x205f, 0x3000,
                                           0x2028, 0x2029}) {
                final String s = String.valueOf((char) cp);
                assertTrue(ExprParser.trim(s).isEmpty(),
                        "expected trimmed away: U+" + Integer.toHexString(cp));
                assertFalse(s.trim().isEmpty(), "precondition: Java trim() does not strip this");
            }
        }

        @Test
        void doesNotStripTheFileSeparatorControlsUnlikeJavaTrim() {
            // U+001C-U+001F: Java's trim() strips these, JS does NOT — the client fails to parse such a
            // guard and DROPS the action, so trimming them away here would be a silent-drop divergence.
            for (int cp = 0x1c; cp <= 0x1f; cp += 1) {
                final String s = String.valueOf((char) cp);
                assertFalse(ExprParser.trim(s).isEmpty(),
                        "expected NOT trimmed: U+" + Integer.toHexString(cp));
                assertTrue(s.trim().isEmpty(), "precondition: Java trim() strips this");
                rejects(s); // and it does not parse, so the guard is an error rather than "absent"
            }
        }

        @Test
        void trimsBothEndsAndLeavesTheInteriorAlone() {
            assertEquals("", ExprParser.trim(""));
            assertEquals("", ExprParser.trim("   "));
            assertEquals("", ExprParser.trim("\t\n\r "));
            assertEquals("a", ExprParser.trim("  a  "));
            assertEquals("a + b", ExprParser.trim(" a + b "));
            assertEquals("a", ExprParser.trim("a"));
        }

        /**
         * The length cap is enforced BEFORE tokenizing, so padding counts against it. A caller mirroring
         * the client's "trim then compile" must trim FIRST — otherwise a padded-but-short guard that the
         * client accepts is rejected here for length. (This is the divergence the first fix missed.)
         */
        @Test
        void paddingCountsAgainstTheLengthCapUntilItIsTrimmed() {
            final String padded = " ".repeat(2001) + "true";
            rejects(padded);                                   // raw: over the 2000-char cap
            accepts(ExprParser.trim(padded));                  // trimmed: a fine 4-char expression
            assertEquals("true", ExprParser.trim(padded));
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

    /**
     * Root/member analysis (ADR-0029 §2, #148 slice 1b-2). The TS side answers these from its AST
     * ({@code referencesRoot} / {@code memberPathsOf}); this port has no AST and answers at TOKEN
     * level, because what the rule needs is narrower than the AST question: a property is always the
     * IDENT after a DOT, and a root is always an IDENT that is not. The pair is pinned across
     * languages by {@code metadata/vectors/actions-framework/}; these cover the port's own branches.
     */
    @Nested
    class RootAnalysis {

        @Test
        void readsRootFindsAFreeIdentifier() {
            assertTrue(ExprParser.readsRoot("row.key", "row"));
            assertTrue(ExprParser.readsRoot("selection.keys", "selection"));
            assertTrue(ExprParser.readsRoot("has(row)", "row"));
            assertTrue(ExprParser.readsRoot("size(selection.keys) > 0", "selection"));
        }

        @Test
        void readsRootIgnoresTheSameNameUsedAsAPROPERTY() {
            // `foo.row` does not read `row` — the whole point of the not-preceded-by-DOT rule.
            assertFalse(ExprParser.readsRoot("foo.row", "row"));
            assertFalse(ExprParser.readsRoot("a.selection.keys", "selection"));
        }

        @Test
        void readsRootIsFalseWhenTheRootIsAbsent() {
            assertFalse(ExprParser.readsRoot("1 + 2", "row"));
            assertFalse(ExprParser.readsRoot("'row'", "row")); // a STRING, not an identifier
        }

        @Test
        void readsMemberFindsExactlyThePair() {
            assertTrue(ExprParser.readsMember("selection.rows[0].id", "selection", "rows"));
            assertTrue(ExprParser.readsMember("size(selection.rows) > 1", "selection", "rows"));
            assertFalse(ExprParser.readsMember("selection.keys", "selection", "rows"));
            assertFalse(ExprParser.readsMember("row.rows", "selection", "rows"));
            // A property named `selection` followed by `.rows` is not the ROOT `selection`.
            assertFalse(ExprParser.readsMember("a.selection.rows", "selection", "rows"));
        }

        @Test
        void readsMemberIsFalseWhenTheRootEndsTheExpression() {
            // The two-token lookahead must not run off the end.
            assertFalse(ExprParser.readsMember("selection", "selection", "rows"));
            assertFalse(ExprParser.readsMember("selection.", "selection", "rows"));
        }

        @Test
        void resolvesMembersAcceptsStaticMemberAccessOnly() {
            assertTrue(ExprParser.resolvesMembers("selection.keys", "selection"));
            assertTrue(ExprParser.resolvesMembers("selection.rows[0].id", "selection"));
            assertTrue(ExprParser.resolvesMembers("1 + 2", "selection")); // never mentions it
        }

        @Test
        void resolvesMembersRejectsWhatCannotBeKnownStatically() {
            // The fail-closed half: a caller proving an expression does NOT read some member cannot do
            // so when the member is computed, or when the root is passed whole.
            assertFalse(ExprParser.resolvesMembers("selection[app.id]", "selection"));
            assertFalse(ExprParser.resolvesMembers("has(selection)", "selection"));
            assertFalse(ExprParser.resolvesMembers("selection", "selection"));
            assertFalse(ExprParser.resolvesMembers("selection == 1", "selection"));
        }

        @Test
        void anUntokenizableSourceAnswersFalseRatherThanThrowing() {
            // The caller has already reported the parse error; a second complaint about a string
            // nobody can read helps no one.
            assertFalse(ExprParser.readsRoot("1 + @", "row"));
            assertFalse(ExprParser.readsMember("1 + @", "selection", "rows"));
            assertTrue(ExprParser.resolvesMembers("1 + @", "selection"));
        }
    }
}
