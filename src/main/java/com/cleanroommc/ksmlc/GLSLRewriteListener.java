package com.cleanroommc.ksmlc;

import chaos.unity.nenggao.AbstractSpan;
import com.cleanroommc.ksmlc.glsl.grammar.GLSLLexer;
import com.cleanroommc.ksmlc.glsl.grammar.GLSLParser;
import com.cleanroommc.ksmlc.glsl.grammar.GLSLParserBaseListener;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStreamRewriter;
import org.antlr.v4.runtime.misc.Interval;
import org.jspecify.annotations.Nullable;

public class GLSLRewriteListener extends GLSLParserBaseListener implements RewriterListener {

    private static final Pattern IMPORT = Pattern.compile("//[ \\t]*@import[ \\t]+([A-Za-z_][A-Za-z_0-9]*)[ \\t]*");
    private final TokenStreamRewriter rewriter;
    private final SourceFile source;
    private final Map<String, KSMLFileContext> modules = new LinkedHashMap<>();
    private final Map<String, String> introducedBy = new LinkedHashMap<>();
    private final Map<String, AbstractSpan> importOrigins = new LinkedHashMap<>();
    private final List<KSMLFileContext> selected;
    private final GLSLPostStrippingContext.Builder builder;
    private final int fileId;
    private final int lineOffset;
    private final PreprocessorDirectives preprocessorDirectives;
    private final Set<String> imported = new HashSet<>();
    private final Set<String> nativeNames = new HashSet<>();
    private final Map<ParserRuleContext, Set<String>> structNames = new IdentityHashMap<>();
    private final List<KSMLFileContext.UnqualifiedFunctionCall> unqualifiedFunctionCalls = new ArrayList<>();
    final List<KSMLFileContext.ModuleMemberReference> referencedFunctions = new ArrayList<>();
    private @Nullable GLVersion version;
    private boolean seenVersion;
    private boolean seenDeclaration;

    public GLSLRewriteListener(
            TokenStreamRewriter rewriter,
            SourceFile source,
            List<KSMLFileContext> contexts,
            List<KSMLFileContext> selected,
            GLSLPostStrippingContext.Builder builder,
            int fileId,
            int lineOffset,
            PreprocessorDirectives preprocessorDirectives) {

        this.rewriter = rewriter;
        this.source = source;
        this.selected = selected;
        this.builder = builder;
        this.fileId = fileId;
        this.lineOffset = lineOffset;
        this.preprocessorDirectives = preprocessorDirectives;
        contexts.forEach(ctx -> modules.putIfAbsent(ctx.moduleName, ctx));
        version = new GLVersion(110, null);
    }

    @Override
    public void enterTranslation_unit(GLSLParser.Translation_unitContext ctx) {
        for (var meta : ctx.importMeta()) {
            var matcher = IMPORT.matcher(meta.getText());
            if (!matcher.matches()) {
                Utils.error(source, Utils.spanFromToken(meta.start), "Expected \"// @import\" followed by exactly one module name");
                continue;
            }

            String name = matcher.group(1);
            if (!imported.add(name)) {
                Utils.error(source, Utils.spanFromToken(meta.start), "Duplicate import of module \"%s\"", name);
                continue;
            }

            var importSpan = Utils.spanFromToken(meta.start);
            importOrigins.put(name, importSpan);
            var target = modules.get(name);
            if (target == null) {
                Utils.error(source, Utils.spanFromToken(meta.start), "Unresolved imported module \"%s\"", name);
            } else {
                select(target, importSpan);
            }
        }
    }

    private void select(KSMLFileContext ctx, AbstractSpan importSpan) {
        if (selected.contains(ctx)) {
            return;
        }

        selected.add(ctx);
        importOrigins.putIfAbsent(ctx.moduleName, importSpan);
        for (String dependency : ctx.requiredModules) {
            var target = modules.get(dependency);
            if (target == null) {
                Utils.error(ctx.sourceFile, ctx.requiredModuleSpans.getOrDefault(dependency,
                        Utils.sourcePosition(ctx.sourceFile, 1, 0, 1)), "Unresolved required module \"%s\"", dependency);
            } else {
                introducedBy.putIfAbsent(dependency, ctx.moduleName);
                select(target, importSpan);
            }
        }
    }

    @Override
    public void enterVersion_directive(GLSLParser.Version_directiveContext ctx) {
        boolean precededByDirective = false;
        for (int i = 0; i < ctx.start.getTokenIndex(); i++) {
            var token = rewriter.getTokenStream().get(i);
            if (token.getChannel() == Token.HIDDEN_CHANNEL && token.getText().startsWith("#")) {
                precededByDirective = true;
                break;
            }
        }

        if (seenVersion || seenDeclaration || precededByDirective) {
            Utils.error(source, Utils.spanFromToken(ctx.start), "\"#version\" must appear once before shader code");
        }

        seenVersion = true;
        builder.setVersion(ctx.number().getText());
        String profile = ctx.profile() == null ? null : ctx.profile().getText();
        builder.setVersionProfile(profile);
        version = GLVersion.parse(source, ctx.number().getText(), profile, Utils.spanFromToken(ctx.start), true);
        deleteTokens(ctx.start, ctx.stop);
    }

    @Override
    public void enterImportMeta(GLSLParser.ImportMetaContext ctx) {
        deleteTokens(ctx.start, ctx.stop);
    }

    @Override
    public void enterExtension_directive(GLSLParser.Extension_directiveContext ctx) {
        if (!seenDeclaration && preprocessorDirectives.depths.floorEntry(ctx.start.getTokenIndex()) == null) {
            builder.addExtension(rewriter.getText(Interval.of(ctx.start.getTokenIndex(), ctx.stop.getTokenIndex())));
            deleteTokens(ctx.start, ctx.stop);
        }
    }

    @Override
    public void enterExternal_declaration(GLSLParser.External_declarationContext ctx) {
        seenDeclaration = true;
    }

    @Override
    public void exitTranslation_unit(GLSLParser.Translation_unitContext ctx) {
        preprocessorDirectives.rewrite(0, rewriter.getTokenStream().size() - 1, modules.keySet(), ref -> {
            var target = modules.get(ref.module());
            if (target == null) {
                Utils.error(source, ref.span(), "Unresolved module \"%s\"", ref.module());
            } else if (!imported.contains(ref.module())) {
                Utils.error(source, ref.span(), "Module \"%s\" must be imported with \"// @import\"", ref.module());
            } else {
                referencedFunctions.add(ref);
                KSMLChecker.checkCall(source, ref, target, true, true);
            }
        },
        (name, span) -> {
            if (structNames.values().stream().noneMatch(names -> names.contains(name))) {
                unqualifiedFunctionCalls.add(new KSMLFileContext.UnqualifiedFunctionCall(name, span));
            }
        }, true, version);

        Token first = ctx.external_declaration().isEmpty()
                ? rewriter.getTokenStream().get(rewriter.getTokenStream().size() - 1)
                : ctx.external_declaration(0).start;

        for (int i = 0; i < first.getTokenIndex(); i++) {
            var token = rewriter.getTokenStream().get(i);
            if (token.getType() == GLSLLexer.PREPROCESSOR_DIRECTIVE) {
                first = token;
                break;
            }
        }

        if (first.getType() != Token.EOF) {
            String text = source.source();
            int offset = first.getStartIndex();
            int lineStart = text.lastIndexOf('\n', offset - 1) + 1;
            String prefix = text.substring(lineStart, offset);
            boolean startsLine = prefix.isBlank();
            rewriter.insertBefore(first, String.format("%s#line %d %d\n%s",
                    startsLine ? "" : "\n", first.getLine() + lineOffset, fileId, startsLine ? prefix : ""));
        }

        KSMLChecker.checkUnqualifiedCalls(source, unqualifiedFunctionCalls, selected, nativeNames);
        for (var module : selected) {
            var required = GLVersion.parse(module.sourceFile, module.glVersion, module.glProfile,
                    Utils.sourcePosition(module.sourceFile, 1, 0, 1), false);
            if (version != null && required != null && !version.satisfies(required)) {
                var introducer = introducedBy.get(module.moduleName);
                String importHint = !imported.contains(module.moduleName) && introducer != null
                        ? String.format(" (indirect import. introduced by \"%s\")", introducer)
                        : "";
                Utils.notice(source, importOrigins.getOrDefault(module.moduleName, Utils.spanFromToken(ctx.start)),
                        "Module \"%s\" requires %s, but shader \"%s\" provides %s%s",
                        module.moduleName, required, source.fileName(), version, importHint);
            }
        }
    }

    @Override
    public void enterFunction_prototype(GLSLParser.Function_prototypeContext ctx) {
        nativeNames.add(ctx.IDENTIFIER().getText());
    }

    @Override
    public void enterStruct_specifier(GLSLParser.Struct_specifierContext ctx) {
        if (ctx.IDENTIFIER() != null) {
            ParserRuleContext scope = ctx;
            while (scope.getParent() != null
                    && !(scope instanceof GLSLParser.Compound_statementContext)
                    && !(scope instanceof GLSLParser.Compound_statement_no_new_scopeContext)
                    && !(scope instanceof GLSLParser.Iteration_statementContext)
                    && !(scope instanceof GLSLParser.Switch_statementContext)
                    && !(scope instanceof GLSLParser.StatementContext && scope.getParent() instanceof GLSLParser.Selection_rest_statementContext)) {
                scope = scope.getParent();
            }
            structNames.computeIfAbsent(scope, key -> new HashSet<>()).add(ctx.IDENTIFIER().getText());
        }
    }

    @Override
    public void enterTypeConstructor(GLSLParser.TypeConstructorContext ctx) {
        var type = ctx.type_specifier().type_specifier_nonarray().type_name();
        if (type != null && !preprocessorDirectives.isMacro(type.getText(), ctx.start) && !Utils.nameVisible(ctx, structNames, type.getText())) {
            unqualifiedFunctionCalls.add(new KSMLFileContext.UnqualifiedFunctionCall(type.getText(),
                    Utils.spanFromToken(type.IDENTIFIER().getSymbol())));
        }
    }

    @Override
    public void enterFunctionCall(GLSLParser.FunctionCallContext ctx) {
        if (ctx.postfix_expression() instanceof GLSLParser.PrimaryContext primary
                && primary.primary_expression().variable_identifier() != null) {
            var name = primary.primary_expression().variable_identifier().IDENTIFIER().getSymbol();
            if (!preprocessorDirectives.isMacro(name.getText(), name) && !Utils.nameVisible(ctx, structNames, name.getText())) {
                unqualifiedFunctionCalls.add(new KSMLFileContext.UnqualifiedFunctionCall(name.getText(), Utils.spanFromToken(name)));
            }
            return;
        }

        if (ctx.postfix_expression() instanceof GLSLParser.MemberAccessContext member) {
            var parameters = ctx.function_call_parameters();
            int count = parameters == null || parameters.VOID() != null ? 0 : parameters.assignment_expression().size();
            if (parameters != null && preprocessorDirectives.containsMacro(parameters.start, parameters.stop)) {
                count = -1;
            }
            rewriteMember(member, count);
        }
    }

    @Override
    public void enterMemberAccess(GLSLParser.MemberAccessContext ctx) {
        if (ctx.getParent() instanceof GLSLParser.FunctionCallContext call && call.postfix_expression() == ctx) {
            return;
        }
        if (!(ctx.postfix_expression() instanceof GLSLParser.PrimaryContext target) || !modules.containsKey(target.getText())) {
            return;
        }

        for (ParserRuleContext scope = ctx.getParent(); scope != null; scope = scope.getParent()) {
            String name = null;
            if (scope instanceof GLSLParser.FunctionCallContext call && call.postfix_expression() instanceof GLSLParser.PrimaryContext primary) {
                name = primary.getText();
            } else if (scope instanceof GLSLParser.TypeConstructorContext call) {
                name = call.type_specifier().getText();
            }
            if (name != null && preprocessorDirectives.isMacro(name, scope.start)) {
                rewriteMember(ctx, -1);
                return;
            }
        }
    }

    private void rewriteMember(GLSLParser.MemberAccessContext member, int count) {
        if (!(member.postfix_expression() instanceof GLSLParser.PrimaryContext primary)
                || (primary.primary_expression().variable_identifier() == null && primary.primary_expression().module_keyword() == null)
                || member.field_selection().variable_identifier() == null) {
            return;
        }

        String module = primary.getText();
        String name = member.field_selection().getText();
        var target = modules.get(module);
        if (target == null && "length".equals(name) && count == 0) {
            return;
        }

        if (target == null) {
            Utils.error(source, Utils.spanFromToken(member.start), "Unresolved module \"%s\"", module);
        } else if (!imported.contains(module)) {
            Utils.error(source, Utils.spanFromToken(member.start), "Module \"%s\" must be imported with \"// @import\"", module);
        } else {
            var reference = new KSMLFileContext.ModuleMemberReference(module, name, Utils.spanFromToken(member.start), version, count);
            referencedFunctions.add(reference);
            KSMLChecker.checkCall(source, reference, target, true, true);
            rewriter.replace(member.start, member.stop, Utils.synthesizeExportedMemberName(module, name));
        }
    }

    @Override
    public TokenStreamRewriter getRewriter() {
        return rewriter;
    }
}
