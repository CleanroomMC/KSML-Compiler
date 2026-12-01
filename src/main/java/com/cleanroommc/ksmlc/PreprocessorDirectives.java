package com.cleanroommc.ksmlc;

import chaos.unity.nenggao.AbstractSpan;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStreamRewriter;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Pattern;

public class PreprocessorDirectives {

    private static final Pattern CONTINUATION = Pattern.compile("\\\\(?:\\r\\n|\\r|\\n)");
    private static final Pattern LEXEME = Pattern.compile("/\\*.*?\\*/|//(?:\\\\(?:\\r\\n|\\r|\\n)|[^\\r\\n])*|\"(?:\\\\.|[^\"\\\\])*\"|\\\\(?:\\r\\n|\\r|\\n)|[A-Za-z_][A-Za-z_0-9]*|##|\\S", Pattern.DOTALL);
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z_0-9]*");

    private record Lexeme(String text, int start, int end) {
    }

    private record Directive(Token token, List<Lexeme> lexemes, Set<String> parameters, int bodyStart) {
    }

    private record MacroBranch(boolean initial, boolean anyDefined, boolean hasElse) {
    }

    private record Edit(int start, int end, String replacement) {
    }

    private final SourceFile source;
    private final TokenStreamRewriter rewriter;
    private final List<Directive> directives = new ArrayList<>();
    private final Set<String> macroNames = new HashSet<>();
    private final Set<Integer> processed = new HashSet<>();
    private final Set<Integer> excluded = new HashSet<>();
    final NavigableMap<Integer, Integer> depths = new TreeMap<>();

    PreprocessorDirectives(SourceFile source, TokenStreamRewriter rewriter, int directiveType) {
        this.source = source;
        this.rewriter = rewriter;
        var conditions = new ArrayDeque<Token>();
        var seenElse = new HashSet<Integer>();
        var tokens = rewriter.getTokenStream();

        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.getType() != directiveType) {
                continue;
            }

            var lexemes = new ArrayList<Lexeme>();
            String original = token.getText();
            var logical = new StringBuilder();
            int[] positions = new int[original.length()];
            var continuations = CONTINUATION.matcher(original);
            int previous = 0;

            while (continuations.find()) {
                for (int j = previous; j < continuations.start(); j++) {
                    positions[logical.length()] = j;
                    logical.append(original.charAt(j));
                }
                previous = continuations.end();
            }

            for (int j = previous; j < original.length(); j++) {
                positions[logical.length()] = j;
                logical.append(original.charAt(j));
            }

            var matcher = LEXEME.matcher(logical);
            while (matcher.find()) {
                String text = matcher.group();
                if (!text.startsWith("/*") && !text.startsWith("//")) {
                    lexemes.add(new Lexeme(text, positions[matcher.start()], positions[matcher.end() - 1] + 1));
                }
            }

            String kind = lexemes.size() < 2 ? "" : lexemes.get(1).text();
            switch (kind) {
                case "if", "ifdef", "ifndef" -> {
                    conditions.push(token);
                }
                case "else", "elif" -> {
                    if (conditions.isEmpty()) {
                        Utils.error(source, Utils.spanFromToken(token), "\"#%s\" has no matching conditional", kind);
                    } else if (seenElse.contains(conditions.getFirst().getTokenIndex())) {
                        Utils.error(source, Utils.spanFromToken(token), "\"#%s\" cannot follow \"#else\"", kind);
                    } else if ("else".equals(kind)) {
                        seenElse.add(conditions.getFirst().getTokenIndex());
                    }
                }
                case "endif" -> {
                    if (conditions.isEmpty()) {
                        Utils.error(source, Utils.spanFromToken(token), "\"#endif\" has no matching conditional");
                    } else {
                        conditions.pop();
                    }
                }
                default -> {
                }
            }

            depths.put(i, conditions.size());
            var parameters = new HashSet<String>();
            int bodyStart = 3;
            if ("define".equals(kind) && lexemes.size() > 3 && "(".equals(lexemes.get(3).text())
                    && token.getText().substring(lexemes.get(2).end(), lexemes.get(3).start()).replaceAll(CONTINUATION.pattern(), "").isEmpty()) {
                bodyStart = 4;
                while (bodyStart < lexemes.size() && !")".equals(lexemes.get(bodyStart).text())) {
                    parameters.add(lexemes.get(bodyStart++).text());
                }
                bodyStart++;
            }
            if ("define".equals(kind) && lexemes.size() > 2) {
                macroNames.add(lexemes.get(2).text());
            }

            directives.add(new Directive(token, lexemes, parameters, bodyStart));
        }

        for (Token opening : conditions) {
            Utils.error(source, Utils.spanFromToken(opening), "Conditional directive is missing \"#endif\"");
        }
    }

    boolean isMacro(String name, Token location) {
        if (!macroNames.contains(name)) {
            return false;
        }

        boolean defined = false;
        var branches = new ArrayDeque<MacroBranch>();
        for (var directive : directives) {
            if (directive.token().getTokenIndex() > location.getTokenIndex()) {
                break;
            }

            var words = directive.lexemes();
            if (excluded.contains(directive.token().getTokenIndex()) || words.size() < 2) {
                continue;
            }

            switch (words.get(1).text()) {
                case "if", "ifdef", "ifndef" -> {
                    branches.push(new MacroBranch(defined, false, false));
                }
                case "elif", "else" -> {
                    if (!branches.isEmpty()) {
                        var branch = branches.pop();
                        branches.push(new MacroBranch(
                                branch.initial(),
                                branch.anyDefined() || defined,
                                branch.hasElse() || "else".equals(words.get(1).text())));
                        defined = branch.initial();
                    }
                }
                case "endif" -> {
                    if (!branches.isEmpty()) {
                        var branch = branches.pop();
                        defined |= branch.anyDefined() || !branch.hasElse() && branch.initial();
                    }
                }
                case "define", "undef" -> {
                    if (words.size() > 2 && name.equals(words.get(2).text())) {
                        defined = "define".equals(words.get(1).text());
                    }
                }
                default -> {
                }
            }
        }

        return defined;
    }

    boolean containsMacro(Token start, Token stop) {
        var tokens = rewriter.getTokenStream();
        for (int i = start.getTokenIndex(); i <= stop.getTokenIndex(); i++) {
            Token token = tokens.get(i);
            if (token.getChannel() == Token.DEFAULT_CHANNEL && isMacro(token.getText(), token)) {
                return true;
            }
        }
        return false;
    }

    void exclude(Token start, Token stop) {
        for (var directive : directives) {
            int index = directive.token().getTokenIndex();
            if (index >= start.getTokenIndex() && index <= stop.getTokenIndex()) {
                processed.add(index);
                excluded.add(index);
            }
        }
    }

    void rewrite(
            int start,
            int stop,
            Set<String> modules,
            Consumer<KSMLFileContext.ModuleMemberReference> qualified,
            BiConsumer<String, AbstractSpan> unqualified,
            boolean shader,
            @Nullable GLVersion callerVersion) {

        for (var directive : directives) {
            Token token = directive.token();
            int index = token.getTokenIndex();
            var words = directive.lexemes();
            if (index < start || index > stop || !processed.add(index) || words.size() < 3 || !"define".equals(words.get(1).text())) {
                continue;
            }

            var edits = new ArrayList<Edit>();
            for (int i = directive.bodyStart(); i < words.size(); i++) {
                var word = words.get(i);
                if (!IDENTIFIER.matcher(word.text()).matches() || i > directive.bodyStart() && ".".equals(words.get(i - 1).text())) {
                    continue;
                }

                boolean memberReference = i + 2 < words.size()
                        && ".".equals(words.get(i + 1).text())
                        && IDENTIFIER.matcher(words.get(i + 2).text()).matches();
                boolean unqualifiedCall = i + 1 < words.size()
                        && "(".equals(words.get(i + 1).text())
                        && !directive.parameters().contains(word.text())
                        && !macroNames.contains(word.text());

                if (!memberReference && !unqualifiedCall) {
                    continue;
                }

                String prefix = token.getText().substring(0, word.start());
                String[] lines = prefix.split("\\r\\n|\\r|\\n", -1);
                int column = lines.length == 1 ? token.getCharPositionInLine() + word.start() : lines[lines.length - 1].length();
                var span = Utils.sourcePosition(source, token.getLine() + lines.length - 1, column, word.text().length());
                if (memberReference) {
                    var member = words.get(i + 2);
                    boolean call = i + 3 < words.size() && "(".equals(words.get(i + 3).text());
                    if (directive.parameters().contains(word.text())
                            && (!call || "length".equals(member.text()) && i + 4 < words.size() && ")".equals(words.get(i + 4).text()))) {
                        continue;
                    }
                    if (!call && !modules.contains(word.text())) {
                        continue;
                    }
                    if (!modules.contains(word.text()) && "length".equals(member.text())
                            && i + 4 < words.size() && ")".equals(words.get(i + 4).text())) {
                        continue;
                    }
                    if (directive.parameters().contains(word.text())
                            || directive.parameters().contains(member.text())
                            || i > directive.bodyStart() && "##".equals(words.get(i - 1).text())
                            || i + 3 < words.size() && "##".equals(words.get(i + 3).text())) {
                        Utils.error(source, span, "KSML module and function names in macros must be literal identifiers");
                        continue;
                    }

                    qualified.accept(new KSMLFileContext.ModuleMemberReference(word.text(), member.text(), span, callerVersion, -1));
                    String name = shader
                            ? Utils.synthesizeExportedMemberName(word.text(), member.text())
                            : Utils.synthesizeModuleMemberName(word.text(), member.text());

                    edits.add(new Edit(word.start(), word.end(), name));
                    edits.add(new Edit(words.get(i + 1).start(), words.get(i + 1).end(), ""));
                    edits.add(new Edit(member.start(), member.end(), ""));

                    i += 2;
                } else {
                    unqualified.accept(word.text(), span);
                }
            }

            if (!edits.isEmpty()) {
                var text = new StringBuilder(token.getText());
                for (int i = edits.size() - 1; i >= 0; i--) {
                    var edit = edits.get(i);
                    var replacement = new StringBuilder(edit.replacement());
                    var splices = CONTINUATION.matcher(token.getText().substring(edit.start(), edit.end()));
                    while (splices.find()) {
                        replacement.append(splices.group());
                    }
                    text.replace(edit.start(), edit.end(), replacement.toString());
                }
                rewriter.replace(token, text.toString());
            }
        }
    }
}
