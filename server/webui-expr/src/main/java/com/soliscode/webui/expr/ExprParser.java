/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.expr;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import org.jspecify.annotations.Nullable;

/**
 * The action-expression parser (ADR-0019 Phase B, B5b-2): a Java port of the {@code @soliscode/expr}
 * hand-written tokenizer + precedence-climbing parser, used to <strong>parse-check</strong>
 * {@code enabledWhen}/{@code visibleWhen} guards and {@code bind} sources at metadata publish time.
 *
 * <p><strong>Parse-only.</strong> Evaluation stays client-side (ADR-0019: the guards are evaluated by the
 * client, and a runtime error fails closed). The server's obligation is publish-time accept/reject parity
 * so server-valid metadata can't silently drop an action client-side — it never needs a value, so there is
 * no evaluator, no context, and no AST exposed here. This is the bespoke action-expression subset, NOT the
 * server virtual-table CEL language.
 *
 * <p>Parity with the TypeScript parser is pinned by the shared fixture at
 * {@code metadata/vectors/expr/expressions.json}, exercised by both sides. Three places where a naive port
 * would silently diverge, and how this handles them:
 * <ul>
 *   <li><b>Whitespace</b> — the TS tokenizer skips ECMAScript {@code \s}, which is NOT the same set as
 *       {@link Character#isWhitespace} (that excludes NBSP/BOM and includes the file/group separators).
 *       {@link #isEcmaSpace} spells out the ECMAScript set instead.</li>
 *   <li><b>Numeric literals</b> — the scanner accepts a run of {@code [0-9.]} with at most one {@code .},
 *       so {@code .5} and {@code 1.} are both valid (JS {@code Number} parses both). Only validity matters
 *       here, never the value, so no numeric conversion is performed at all.</li>
 *   <li><b>String escapes</b> — only {@code \n} and {@code \t} are special; every other escape drops the
 *       backslash and keeps the next character literally (so {@code \"} keeps the string open). Escape
 *       handling decides where a string ENDS, so it changes accept/reject and must match exactly.</li>
 * </ul>
 */
public final class ExprParser {

    /** The built-in functions the grammar recognizes; anything else is a parse error (a metadata typo). */
    private static final Set<String> FUNCTIONS = Set.of("size", "has");

    /** IDENT tokens that are never a context reference: the keyword literals and the {@code in} operator. */
    private static final Set<String> KEYWORD_IDENTS = Set.of("true", "false", "null", "in");

    // Bounds on metadata-authored source, so a pathological expression can't exhaust the stack/CPU: a
    // guard is a short predicate, never a program. Both must match the TS parser's bounds.
    private static final int MAX_SOURCE_LENGTH = 2000;
    private static final int MAX_DEPTH = 256;

    // Multi-character operators first so the scanner is greedy (`==` before `=`, `<=` before `<`).
    private static final List<String> OPERATORS = List.of(
            "==", "!=", "<=", ">=", "&&", "||",
            "(", ")", "[", "]", ".", ",", "!", "<", ">", "+", "-", "*", "/", "%");

    // Binary operators by precedence (lowest binds loosest). `in` is a keyword operator (an `ident` token).
    private static final List<List<String>> BINARY_LEVELS = List.of(
            List.of("||"),
            List.of("&&"),
            List.of("==", "!="),
            List.of("<", "<=", ">", ">=", "in"),
            List.of("+", "-"),
            List.of("*", "/", "%"));

    private final List<Token> tokens;
    private int pos;
    private int depth;

    private ExprParser(final List<Token> toks) {
        this.tokens = toks;
    }

    /**
     * Parse-check an action-expression source. Returns normally when the source is well-formed; throws
     * {@link ExprParseException} otherwise. A caller that evaluates uses {@link Expr#compile}, which parses
     * the same way.
     *
     * @param source the raw expression text, exactly as authored in the metadata
     * @throws ExprParseException if the source is not a well-formed action expression
     */
    public static void check(final String source) {
        parse(source);
    }

    /**
     * Parse {@code source} into the tree {@link Expr} evaluates (ADR-0055 D3), the Java twin of the TS
     * {@code parse}.
     *
     * @param source the raw expression text
     * @return the root node
     * @throws ExprParseException if the source is not a well-formed action expression
     */
    static Node parse(final String source) {
        final ExprParser parser = new ExprParser(tokenize(source));
        final Node root = parser.expression(0);
        final Token tok = parser.peek();
        if (tok.type != TokenType.EOF) {
            throw new ExprParseException("unexpected \"" + tok.value + "\"", tok.pos);
        }
        return root;
    }

    /**
     * Whether {@code source} parses. Convenience for callers that only branch on validity; prefer
     * {@link #check} where the position/message is wanted for a diagnostic.
     *
     * @param source the raw expression text, exactly as authored in the metadata
     * @return {@code true} if {@link #check} would return normally, {@code false} if it would throw
     */
    public static boolean isValid(final String source) {
        try {
            check(source);
            return true;
        } catch (final ExprParseException e) {
            return false;
        }
    }

    /**
     * Trim {@code source} exactly as JavaScript's {@code String.prototype.trim()} would — stripping the
     * ECMAScript whitespace set, no more and no less.
     *
     * <p>A caller normalizing an expression before {@link #check} <strong>must</strong> use this rather
     * than {@link String#trim} or {@link String#strip}, because all three disagree:
     *
     * <ul>
     *   <li>Java {@code trim()} strips everything {@code <= U+0020} — including U+001C-U+001F, which JS
     *       does NOT trim. A guard of only those would look blank (so "absent", accepted) here while the
     *       client fails to parse it and DROPS the action — the exact silent client-side drop this
     *       parse-check exists to prevent.</li>
     *   <li>Java {@code trim()} does NOT strip NBSP (U+00A0), NNBSP (U+202F) or the BOM (U+FEFF), which
     *       JS does — so a whitespace-only guard the client treats as absent would be rejected here.</li>
     *   <li>{@link String#strip}/{@link String#isBlank} use {@link Character#isWhitespace}, which
     *       disagrees with JS on those same characters in both directions.</li>
     * </ul>
     *
     * <p>Trimming is <em>not</em> redundant with the tokenizer's whitespace skipping: {@link #check}
     * enforces the source-length cap BEFORE tokenizing, so leading/trailing padding counts against it.
     * A caller mirroring a client "trim then compile" path must therefore trim first, or it will reject
     * padded sources the client accepts.
     *
     * @param source the expression text to trim
     * @return {@code source} without its leading and trailing ECMAScript whitespace and line terminators
     */
    public static String trim(final String source) {
        int start = 0;
        int end = source.length();
        while (start < end && isEcmaSpace(source.charAt(start))) {
            start += 1;
        }
        while (end > start && isEcmaSpace(source.charAt(end - 1))) {
            end -= 1;
        }
        return source.substring(start, end);
    }


    /**
     * Whether {@code source} reads {@code root} as a free identifier — the base of a member chain, or
     * the whole value.
     *
     * <p>Token-level, deliberately. The TS side answers this from its AST ({@code referencesRoot} /
     * {@code memberPathsOf}); this port has no AST, and porting one would be a second implementation
     * of a subtle rule — the two-gate drift this repo has already been bitten by. What it needs to
     * decide is narrower than the AST question: "does this expression mention `selection.rows`", which
     * a token scan answers exactly, because a property is always the IDENT after a DOT and a root is
     * always an IDENT that is not. The pair is pinned by the shared action vectors.
     *
     * <p>A source that will not tokenize answers {@code false}: the caller has already reported the
     * parse error, and a second complaint about a string nobody can read helps no one.
     *
     * @param source the raw expression text
     * @param root the identifier to look for as a free root, e.g. {@code selection}
     * @return {@code true} if some IDENT token equal to {@code root} is not preceded by a DOT
     */
    public static boolean readsRoot(final String source, final String root) {
        final List<Token> toks = tokensOrEmpty(source);
        for (int i = 0; i < toks.size(); i++) {
            if (isRootIdent(toks, i, root)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code source} reads {@code root.member} specifically (e.g. {@code selection.rows}).
     *
     * <p>Token-level like {@link #readsRoot}: it matches the three tokens {@code root . member}, so a member
     * reached as {@code root["member"]} or through parentheses is not found. A source that will not tokenize
     * answers {@code false}.
     *
     * @param source the raw expression text
     * @param root the free root identifier, e.g. {@code selection}
     * @param member the property name read off it, e.g. {@code rows}
     * @return {@code true} if {@code root.member} appears with {@code root} as a free root
     */
    public static boolean readsMember(final String source, final String root, final String member) {
        final List<Token> toks = tokensOrEmpty(source);
        for (int i = 0; i < toks.size(); i++) {
            if (isRootIdent(toks, i, root)
                    && i + 2 < toks.size()
                    && toks.get(i + 1).type() == TokenType.OP
                    && ".".equals(toks.get(i + 1).value())
                    && toks.get(i + 2).type() == TokenType.IDENT
                    && member.equals(toks.get(i + 2).value())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether EVERY use of {@code root} names a member statically — {@code root.x}, never {@code
     * root[expr]} or a bare {@code root} passed whole.
     *
     * <p>The fail-closed half: a caller that must prove an expression does NOT read some member cannot
     * do so when the member is computed at runtime, so it needs to know that it cannot. Mirrors the TS
     * {@code memberPathsOf} returning {@code undefined} for exactly these two shapes.
     *
     * <p>A source that never uses {@code root}, and one that will not tokenize, answer {@code true}: there
     * is no use of it to fail on.
     *
     * @param source the raw expression text
     * @param root the free root identifier whose uses are checked
     * @return {@code true} if every free use of {@code root} is followed by a DOT, {@code false} if any is
     *     bare, indexed, or used as a value
     */
    public static boolean resolvesMembers(final String source, final String root) {
        final List<Token> toks = tokensOrEmpty(source);
        for (int i = 0; i < toks.size(); i++) {
            if (!isRootIdent(toks, i, root)) {
                continue;
            }
            if (i + 1 >= toks.size() || toks.get(i + 1).type() != TokenType.OP) {
                return false; // a bare `root` — the whole object
            }
            final String next = toks.get(i + 1).value();
            if ("[".equals(next)) {
                return false; // `root[expr]` names a property only known at runtime
            }
            if (!".".equals(next)) {
                return false; // `root` used as a value: `has(root)`, `root == x`, …
            }
        }
        return true;
    }

    /**
     * Every free root the expression reads, sorted: each IDENT that is not a property (after a DOT), not
     * a keyword literal ({@code true}/{@code false}/{@code null}), not the {@code in} operator, and not a
     * builtin callee (an IDENT followed by {@code (}). The TS twin is {@code rootsOf} in
     * {@code expr/src/roots.ts}; the pair is pinned by {@code metadata/vectors/expr-roots/roots.json}
     * (#299). A source that will not tokenize answers the empty set, as {@link #readsRoot} does.
     *
     * @param source the raw expression text
     * @return the free root identifiers, in natural string order; empty if there are none
     */
    public static Set<String> rootsOf(final String source) {
        final List<Token> toks = tokensOrEmpty(source);
        final Set<String> roots = new TreeSet<>();
        for (int i = 0; i < toks.size(); i++) {
            final Token token = toks.get(i);
            if (token.type() != TokenType.IDENT || KEYWORD_IDENTS.contains(token.value())) {
                continue;
            }
            if (i > 0 && toks.get(i - 1).type() == TokenType.OP && ".".equals(toks.get(i - 1).value())) {
                continue; // a property
            }
            if (i + 1 < toks.size() && toks.get(i + 1).type() == TokenType.OP
                    && "(".equals(toks.get(i + 1).value())) {
                continue; // a callee
            }
            roots.add(token.value());
        }
        return roots;
    }

    /**
     * The COMPLETE set of static member names read off {@code root} (each {@code root.<ident>}), or empty
     * when any use of {@code root} is not {@code root.<ident>}: a bare {@code root}, or {@code root[expr]}.
     * Unlike {@link #readsMember}, it finds a member nobody named, which is how a publish check catches
     * {@code intent.typo} (#299). The TS twin is {@code memberPathsOf}, pinned by the same fixture.
     *
     * <p>Parentheses that only group the root are stepped through, so {@code (intent).price} reads
     * {@code price}; a call's parentheses are not, so {@code has(intent)} is a whole-root use.
     *
     * @param source the raw expression text
     * @param root the free root identifier whose members are collected
     * @return the member names in natural string order (an empty set when {@code root} is never read, or the
     *     source will not tokenize), or {@link Optional#empty()} when some use of {@code root} is not
     *     {@code root.<ident>}
     */
    public static Optional<Set<String>> membersOf(final String source, final String root) {
        final List<Token> toks = tokensOrEmpty(source);
        final Set<String> members = new TreeSet<>();
        for (int i = 0; i < toks.size(); i++) {
            if (!isRootIdent(toks, i, root)) {
                continue;
            }
            // A GROUP around the lone root is the root (the TS parser returns a group's inner node, so
            // `(intent).price` reads `price` there too): step out through balanced `( … )`, but never
            // through a call's parentheses (`has(intent)` passes the root whole). Code review of !490.
            int open = i;
            int close = i;
            while (open > 0 && close + 1 < toks.size() && isOp(toks.get(open - 1), "(")
                    && isOp(toks.get(close + 1), ")")
                    && (open < 2 || toks.get(open - 2).type() != TokenType.IDENT
                            || KEYWORD_IDENTS.contains(toks.get(open - 2).value()))) {
                open -= 1;
                close += 1;
            }
            if (close + 2 < toks.size() && isOp(toks.get(close + 1), ".")
                    && toks.get(close + 2).type() == TokenType.IDENT) {
                members.add(toks.get(close + 2).value());
            } else {
                return Optional.empty();
            }
        }
        return Optional.of(members);
    }

    private static boolean isOp(final Token token, final String op) {
        return token.type() == TokenType.OP && op.equals(token.value());
    }

    /** An IDENT equal to {@code root} that is NOT a property (i.e. not preceded by a DOT). */
    private static boolean isRootIdent(final List<Token> toks, final int i, final String root) {
        final Token token = toks.get(i);
        if (token.type() != TokenType.IDENT || !root.equals(token.value())) {
            return false;
        }
        if (i == 0) {
            return true;
        }
        final Token previous = toks.get(i - 1);
        return previous.type() != TokenType.OP || !".".equals(previous.value());
    }

    private static List<Token> tokensOrEmpty(final String source) {
        try {
            return tokenize(source);
        } catch (final ExprParseException e) {
            return List.of();
        }
    }

    private enum TokenType { NUM, STR, IDENT, OP, EOF }

    private record Token(TokenType type, String value, int pos) { }

    /**
     * ECMAScript {@code \s}: the Unicode space separators plus the ASCII whitespace controls, LS/PS, and
     * the BOM. Spelled out rather than delegating to {@link Character#isWhitespace}, which disagrees on
     * NBSP (U+00A0), NNBSP (U+202F), and the BOM (U+FEFF) — all of which JS treats as whitespace — and
     * which conversely treats U+001C–U+001F as whitespace where JS does not.
     */
    private static boolean isEcmaSpace(final char ch) {
        return switch (ch) {
            case '\t', '\n', '', '\f', '\r', ' ', ' ', ' ', ' ', ' ',
                 ' ', ' ', '　', '﻿' -> true;
            default -> ch >= ' ' && ch <= ' ';
        };
    }

    private static boolean isDigit(final char ch) {
        return ch >= '0' && ch <= '9';
    }

    private static boolean isIdentStart(final char ch) {
        return ch == '_' || (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
    }

    private static boolean isIdentPart(final char ch) {
        return isIdentStart(ch) || isDigit(ch);
    }

    private static List<Token> tokenize(final String src) {
        if (src.length() > MAX_SOURCE_LENGTH) {
            throw new ExprParseException("expression exceeds " + MAX_SOURCE_LENGTH + " characters", 0);
        }
        final List<Token> out = new ArrayList<>();
        int i = 0;
        while (i < src.length()) {
            final char ch = src.charAt(i);
            if (isEcmaSpace(ch)) {
                i += 1;
                continue;
            }
            // A number starts at a digit, or at a `.` immediately followed by a digit (so `.5` scans as a
            // number while a bare `.` scans as the member operator).
            if (isDigit(ch) || (ch == '.' && i + 1 < src.length() && isDigit(src.charAt(i + 1)))) {
                i = scanNumber(src, i, out);
                continue;
            }
            if (ch == '"' || ch == '\'') {
                i = scanString(src, i, out);
                continue;
            }
            if (isIdentStart(ch)) {
                i = scanIdent(src, i, out);
                continue;
            }
            final String op = matchOperator(src, i);
            if (op == null) {
                throw new ExprParseException("unexpected character \"" + ch + "\"", i);
            }
            out.add(new Token(TokenType.OP, op, i));
            i += op.length();
        }
        out.add(new Token(TokenType.EOF, "", src.length()));
        return out;
    }

    /**
     * Scan a number starting at {@code start}, appending its token; returns the index just past it. More
     * than one {@code .} is refused.
     */
    private static int scanNumber(final String src, final int start, final List<Token> out) {
        int i = start;
        int dots = 0;
        while (i < src.length() && (isDigit(src.charAt(i)) || src.charAt(i) == '.')) {
            if (src.charAt(i) == '.') {
                dots += 1;
            }
            i += 1;
        }
        final String value = src.substring(start, i);
        if (dots > 1) {
            throw new ExprParseException("invalid number \"" + value + "\"", start);
        }
        // Digits and at most one `.`: `Double.parseDouble` and JS `Number` both round such text to nearest,
        // so the literal's value agrees across the two evaluators (ADR-0055 D3).
        out.add(new Token(TokenType.NUM, value, start));
        return i;
    }

    /** Scan an identifier starting at {@code start}, appending its token; returns the index just past it. */
    private static int scanIdent(final String src, final int start, final List<Token> out) {
        int i = start;
        while (i < src.length() && isIdentPart(src.charAt(i))) {
            i += 1;
        }
        out.add(new Token(TokenType.IDENT, src.substring(start, i), start));
        return i;
    }

    /**
     * Scan a quoted string starting at {@code start}, appending its token; returns the index just past the
     * closing quote. Only {@code \n}/{@code \t} are special — every other escape yields the escaped
     * character literally, and a trailing backslash consumes past the end so the string is unterminated.
     */
    private static int scanString(final String src, final int start, final List<Token> out) {
        final char quote = src.charAt(start);
        final StringBuilder value = new StringBuilder();
        int i = start + 1;
        while (i < src.length() && src.charAt(i) != quote) {
            if (src.charAt(i) == '\\') {
                final char next = i + 1 < src.length() ? src.charAt(i + 1) : '\0';
                if (i + 1 < src.length()) {
                    value.append(switch (next) {
                        case 'n' -> '\n';
                        case 't' -> '\t';
                        default -> next;
                    });
                }
                i += 2;
                continue;
            }
            value.append(src.charAt(i));
            i += 1;
        }
        if (i >= src.length()) {
            throw new ExprParseException("unterminated string", start);
        }
        i += 1; // closing quote
        out.add(new Token(TokenType.STR, value.toString(), start));
        return i;
    }

    /** The longest operator matching at {@code i} (the table is ordered multi-char first), or null. */
    private static @Nullable String matchOperator(final String src, final int i) {
        for (final String op : OPERATORS) {
            if (src.startsWith(op, i)) {
                return op;
            }
        }
        return null;
    }

    private Token peek() {
        return pos < tokens.size() ? tokens.get(pos) : new Token(TokenType.EOF, "", -1);
    }

    private Token next() {
        final Token tok = peek();
        pos += 1;
        return tok;
    }

    private boolean isOp(final String value) {
        final Token tok = peek();
        return tok.type == TokenType.OP && tok.value.equals(value);
    }

    /** True when the cursor is on the binary operator {@code op} (an OP token, or the `in` keyword ident). */
    private boolean isBinary(final String op) {
        final Token tok = peek();
        return "in".equals(op)
                ? tok.type == TokenType.IDENT && "in".equals(tok.value)
                : tok.type == TokenType.OP && tok.value.equals(op);
    }

    /**
     * Precedence-climbing descent. Bounds recursion depth (nested groups/lists/operators) so a pathological
     * expression can't overflow the stack. Every descent counts — including the per-precedence-level ones,
     * so a trivial expression already costs one frame per level — and the decrement restores it for sibling
     * parses. Counted exactly as the TS parser does, so a borderline source lands the same way on both.
     */
    private Node expression(final int level) {
        depth += 1;
        if (depth > MAX_DEPTH) {
            throw new ExprParseException("expression is too deeply nested", peek().pos);
        }
        try {
            if (level >= BINARY_LEVELS.size()) {
                return unary();
            }
            Node left = expression(level + 1);
            final List<String> ops = BINARY_LEVELS.get(level);
            for (;;) {
                String matched = null;
                for (final String op : ops) {
                    if (isBinary(op)) {
                        matched = op;
                        break;
                    }
                }
                if (matched == null) {
                    return left;
                }
                next();
                left = new Node.Binary(matched, left, expression(level + 1));
            }
        } finally {
            depth -= 1;
        }
    }

    private Node unary() {
        if (isOp("!") || isOp("-")) {
            final String op = next().value;
            return new Node.Unary(op, unary());
        }
        return postfix();
    }

    private Node postfix() {
        Node node = primary();
        for (;;) {
            if (isOp(".")) {
                next();
                final Token prop = next();
                if (prop.type != TokenType.IDENT) {
                    throw new ExprParseException("expected a property name after \".\"", prop.pos);
                }
                node = new Node.Member(node, prop.value);
            } else if (isOp("[")) {
                next();
                final Node index = expression(0);
                expect("]");
                node = new Node.Index(node, index);
            } else {
                return node;
            }
        }
    }

    private Node primary() {
        final Token tok = next();
        if (tok.type == TokenType.NUM) {
            return new Node.Num(Double.parseDouble(tok.value));
        }
        if (tok.type == TokenType.STR) {
            return new Node.Str(tok.value);
        }
        if (tok.type == TokenType.OP && "(".equals(tok.value)) {
            // A group produces no node of its own: the TS parser returns the INNER node, so `has((a.b))`
            // sees a member argument and is accepted. Propagate the inner kind to match.
            final Node inner = expression(0);
            expect(")");
            return inner;
        }
        if (tok.type == TokenType.OP && "[".equals(tok.value)) {
            return list();
        }
        if (tok.type == TokenType.IDENT) {
            if (isOp("(")) {
                return call(tok.value, tok.pos);
            }
            return keywordOrIdent(tok.value);
        }
        throw new ExprParseException(
                "unexpected \"" + (tok.value.isEmpty() ? "end of input" : tok.value) + "\"", tok.pos);
    }

    /** {@code true}/{@code false}/{@code null} are keyword literals; any other ident is a context reference. */
    private static Node keywordOrIdent(final String name) {
        return switch (name) {
            case "true" -> new Node.Bool(true);
            case "false" -> new Node.Bool(false);
            case "null" -> new Node.Null();
            default -> new Node.Ident(name);
        };
    }

    private Node list() {
        final List<Node> elements = new ArrayList<>();
        if (!isOp("]")) {
            do {
                elements.add(expression(0));
            } while (consume(","));
        }
        expect("]");
        return new Node.ListLit(elements);
    }

    private Node call(final String name, final int namePos) {
        if (!FUNCTIONS.contains(name)) {
            throw new ExprParseException("unknown function \"" + name + "\"", namePos);
        }
        expect("(");
        final List<Node> args = new ArrayList<>();
        if (!isOp(")")) {
            do {
                args.add(expression(0));
            } while (consume(","));
        }
        expect(")");
        if (args.size() != 1) {
            throw new ExprParseException(name + "() takes exactly one argument", namePos);
        }
        final Node firstArg = args.get(0);
        // `has(x)` tests member/index PRESENCE, so its argument must be a member/index expression — a
        // resolved value can't distinguish "missing" from "present but null".
        if ("has".equals(name) && !(firstArg instanceof Node.Member) && !(firstArg instanceof Node.Index)) {
            throw new ExprParseException(
                    "has() requires a member or index expression, e.g. has(row.qty)", namePos);
        }
        return new Node.Call(name, firstArg);
    }

    private boolean consume(final String op) {
        if (isOp(op)) {
            next();
            return true;
        }
        return false;
    }

    private void expect(final String op) {
        final Token tok = next();
        if (tok.type != TokenType.OP || !tok.value.equals(op)) {
            throw new ExprParseException(
                    "expected \"" + op + "\" but found \""
                            + (tok.value.isEmpty() ? "end of input" : tok.value) + "\"", tok.pos);
        }
    }
}
