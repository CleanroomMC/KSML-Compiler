package com.cleanroommc.ksmlc;

import com.cleanroommc.ksmlc.glsl.grammar.KSMLParser.*;
import com.cleanroommc.ksmlc.glsl.grammar.KSMLParserBaseListener;

import java.util.*;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.TokenStreamRewriter;
import org.antlr.v4.runtime.misc.Interval;
import org.jspecify.annotations.Nullable;

public class KSMLRewriteListener extends KSMLParserBaseListener implements RewriterListener {

    private final TokenStreamRewriter rewriter;
    private final SourceFile source;
    private final KSMLFileContext.Builder builder;
    private final int fileId;
    private final Set<String> features;
    private final int lineOffset;
    private final PreprocessorDirectives preprocessorDirectives;
    private final Map<ParserRuleContext, Set<String>> structNames = new IdentityHashMap<>();
    private final Set<String> macroStructNames = new HashSet<>();
    private final ArrayList<KSMLFileContext.UnqualifiedFunctionCall> macroCalls = new ArrayList<>();
    private final Set<String> dependencies = new HashSet<>();
    private final ArrayList<KSMLFileContext.ModuleMemberReference> functionReferences = new ArrayList<>();
    private int lastRequiresLine = -1;
    private @Nullable String moduleName;
    private @Nullable GLVersion moduleVersion;
    private @Nullable GLVersion functionVersion;
    private boolean enabled;
    private boolean exported;

    public KSMLRewriteListener(
            TokenStreamRewriter rewriter,
            SourceFile source,
            KSMLFileContext.Builder builder,
            int fileId,
            Set<String> features,
            int lineOffset,
            PreprocessorDirectives preprocessorDirectives) {

        this.rewriter = rewriter;
        this.source = source;
        this.builder = builder;
        this.fileId = fileId;
        this.features = features;
        this.lineOffset = lineOffset;
        this.preprocessorDirectives = preprocessorDirectives;
    }

    private boolean isEnabled(KsmlDeclarationContext declaration) {
        return declaration.declarationMeta().stream().allMatch(meta -> meta.featureMeta() == null || features.contains(meta.featureMeta().IDENTIFIER().getText()));
    }

    @Override
    public void enterKsmlTranslationUnit(KsmlTranslationUnitContext ctx) {
        if (ctx.glVersionMeta().size() != 1) {
            Utils.error(source, Utils.spanFromToken(ctx.moduleMeta().start),
                    "A module must declare exactly one \"@gl_version\"");
        }
    }

    @Override
    public void enterModuleMeta(ModuleMetaContext ctx) {
        moduleName = ctx.IDENTIFIER().getText();
        builder.setModule(moduleName);
        deleteTokens(ctx.start, ctx.stop);
    }

    @Override
    public void enterRequiresMeta(RequiresMetaContext ctx) {
        String name = ctx.IDENTIFIER().getText();
        if (ctx.start.getLine() == lastRequiresLine) {
            Utils.error(source, Utils.spanFromToken(ctx.start), "\"@requires\" declarations must appear on separate lines");
        }
        lastRequiresLine = ctx.stop.getLine();
        if (!dependencies.add(name)) {
            Utils.error(source, Utils.spanFromToken(ctx.IDENTIFIER().getSymbol()), "Duplicate requirement of module \"%s\"", name);
        } else {
            builder.addRequiredModule(name, Utils.spanFromToken(ctx.IDENTIFIER().getSymbol()));
        }
        deleteTokens(ctx.start, ctx.stop);
    }

    @Override
    public void enterGlVersionMeta(GlVersionMetaContext ctx) {
        String profile = ctx.glVersionIdent() == null ? null : ctx.glVersionIdent().getText();
        builder.setGlVersion(ctx.VERSION_NUMBER().getText(), profile);
        moduleVersion = GLVersion.parse(source, ctx.VERSION_NUMBER().getText(), profile, Utils.spanFromToken(ctx.start), false);
        deleteTokens(ctx.start, ctx.stop);
    }

    @Override
    public void enterKsmlDeclaration(KsmlDeclarationContext ctx) {
        functionReferences.clear();
        enabled = isEnabled(ctx);
        exported = false;
        functionVersion = moduleVersion;
        structNames.clear();
        if (!enabled) {
            preprocessorDirectives.exclude(ctx.start, ctx.stop);
            deleteTokens(ctx.start, ctx.stop);
            return;
        }

        boolean hasRequirement = false;
        for (var meta : ctx.declarationMeta()) {
            if (meta.exportMeta() != null) {
                if (exported) {
                    Utils.error(source, Utils.spanFromToken(meta.start),
                            "A declaration may have only one \"@export\"");
                }
                exported = true;
            } else if (meta.glRequiresMeta() != null) {
                if (hasRequirement) {
                    Utils.error(source, Utils.spanFromToken(meta.start),
                            "A declaration may have only one \"@gl_requires\"");
                }
                hasRequirement = true;
                var requirement = meta.glRequiresMeta();
                functionVersion = GLVersion.parse(source, requirement.VERSION_NUMBER().getText(),
                        requirement.glVersionIdent() == null ? null : requirement.glVersionIdent().getText(),
                        Utils.spanFromToken(requirement.start), false);
            }
            deleteTokens(meta.start, meta.stop);
        }
    }

    @Override
    public void enterCodeBlock(CodeBlockContext ctx) {
        if (!enabled) {
            return;
        }

        deleteTokens(ctx.AT().getSymbol(), ctx.TRIPLE_QUOTE(0).getSymbol());
        replaceWithNewline(ctx.TRIPLE_QUOTE(1).getSymbol());
    }

    @Override
    public void enterFunction_definition(Function_definitionContext ctx) {
        if (!enabled) {
            return;
        }

        String moduleName = Objects.requireNonNull(this.moduleName, "moduleName");
        var prototype = ctx.function_prototype();
        String name = prototype.IDENTIFIER().getText();
        builder.addMemberName(name, name);
        if (exported) {
            builder.addExportable(
                    name,
                    name,
                    functionVersion == null ? null : Integer.toString(functionVersion.number()),
                    KSMLFileContext.ExportTargetType.FUNCTION);
        }

        int count = prototype.function_parameters() == null
                ? 0
                : prototype.function_parameters().parameter_declaration().size();
        if (prototype.function_parameters() != null && "void".equals(prototype.function_parameters().getText())) {
            count = 0;
        }

        builder.addFunction(new KSMLFileContext.FunctionInfo(
                name,
                count,
                exported,
                functionVersion,
                Utils.spanFromToken(prototype.start)));

        if (exported) {
            addExportedWrapper(prototype);
        }

        rewriter.replace(prototype.IDENTIFIER().getSymbol(), Utils.synthesizeModuleMemberName(moduleName, name));
        builder.addDeclarationPrototype(rewriter.getText(Interval.of(prototype.start.getTokenIndex(), prototype.stop.getTokenIndex())));
        rewriter.insertBefore(ctx.start, String.format("\n#line %d %d\n", ctx.start.getLine() + lineOffset, fileId));
    }

    @Override
    public void exitKsmlDeclaration(KsmlDeclarationContext ctx) {
        if (enabled) {
            var modules = new HashSet<>(dependencies);
            modules.add(Objects.requireNonNull(moduleName));
            preprocessorDirectives.rewrite(ctx.start.getTokenIndex(), ctx.stop.getTokenIndex(), modules,
                    builder::addModuleMemberReference,
                    (name, span) -> macroCalls.add(new KSMLFileContext.UnqualifiedFunctionCall(name, span)),
                    false, functionVersion);
            builder.addFunctionBody(new KSMLFileContext.FunctionBody(
                    ctx.codeBlock().function_definition().function_prototype().IDENTIFIER().getText(),
                    ctx.start.getTokenIndex(), ctx.stop.getTokenIndex(), List.copyOf(functionReferences)));
        }
    }

    @Override
    public void exitKsmlTranslationUnit(KsmlTranslationUnitContext ctx) {
        var modules = new HashSet<>(dependencies);
        modules.add(Objects.requireNonNull(moduleName));
        preprocessorDirectives.rewrite(0, rewriter.getTokenStream().size() - 1, modules,
                builder::addModuleMemberReference,
                (name, span) -> macroCalls.add(new KSMLFileContext.UnqualifiedFunctionCall(name, span)),
                false, moduleVersion);
        for (var call : macroCalls) {
            if (!macroStructNames.contains(call.name())) {
                builder.addUnqualifiedFunctionCall(call.name(), call.span());
            }
        }
    }

    private void addExportedWrapper(Function_prototypeContext prototype) {
        String moduleName = Objects.requireNonNull(this.moduleName, "moduleName");
        String name = prototype.IDENTIFIER().getText();
        var wrapper = new TokenStreamRewriter(rewriter.getTokenStream());
        wrapper.replace(prototype.IDENTIFIER().getSymbol(), Utils.synthesizeExportedMemberName(moduleName, name));
        var arguments = new ArrayList<String>();
        var usedNames = new HashSet<String>();
        if (prototype.function_parameters() != null && !"void".equals(prototype.function_parameters().getText())) {
            for (var parameter : prototype.function_parameters().parameter_declaration()) {
                if (parameter.parameter_declarator() != null) {
                    usedNames.add(parameter.parameter_declarator().IDENTIFIER().getText());
                }
            }
            for (var parameter : prototype.function_parameters().parameter_declaration()) {
                String argument;
                if (parameter.parameter_declarator() != null) {
                    argument = parameter.parameter_declarator().IDENTIFIER().getText();
                } else {
                    argument = "ksml_arg_" + arguments.size();
                    while (usedNames.contains(argument)) {
                        argument += "_";
                    }
                    usedNames.add(argument);
                    wrapper.insertAfter(parameter.stop, " " + argument);
                }
                arguments.add(argument);
            }
        }

        boolean returnsVoid = prototype
                .fully_specified_type()
                .type_specifier()
                .type_specifier_nonarray().VOID() != null;

        String signature = wrapper.getText(Interval.of(prototype.start.getTokenIndex(), prototype.stop.getTokenIndex()));

        builder.addExportedWrapper(String.format("#line %d %d\n%s { %s%s(%s); }\n",
                prototype.start.getLine() + lineOffset,
                fileId,
                signature,
                returnsVoid ? "" : "return ",
                Utils.synthesizeModuleMemberName(moduleName, name),
                String.join(", ", arguments)));
    }

    @Override
    public void enterStruct_specifier(Struct_specifierContext ctx) {
        if (enabled && ctx.IDENTIFIER() != null) {
            macroStructNames.add(ctx.IDENTIFIER().getText());
            ParserRuleContext scope = ctx;
            while (scope.getParent() != null
                    && !(scope instanceof Compound_statementContext)
                    && !(scope instanceof Compound_statement_no_new_scopeContext)
                    && !(scope instanceof Iteration_statementContext)
                    && !(scope instanceof Switch_statementContext)
                    && !(scope instanceof StatementContext && scope.getParent() instanceof Selection_rest_statementContext)) {
                scope = scope.getParent();
            }
            structNames.computeIfAbsent(scope, key -> new HashSet<>()).add(ctx.IDENTIFIER().getText());
        }
    }

    @Override
    public void enterTypeConstructor(TypeConstructorContext ctx) {
        var type = ctx.type_specifier().type_specifier_nonarray().type_name();
        if (enabled && type != null && !preprocessorDirectives.isMacro(type.getText(), ctx.start) && !Utils.nameVisible(ctx, structNames, type.getText())) {
            builder.addUnqualifiedFunctionCall(type.getText(), Utils.spanFromToken(type.IDENTIFIER().getSymbol()));
        }
    }

    @Override
    public void enterFunctionCall(FunctionCallContext ctx) {
        if (!enabled) {
            return;
        }

        var parameters = ctx.function_call_parameters();
        int count = parameters == null || parameters.VOID() != null ? 0 : parameters.assignment_expression().size();
        if (parameters != null && preprocessorDirectives.containsMacro(parameters.start, parameters.stop)) {
            count = -1;
        }
        if (ctx.postfix_expression() instanceof PrimaryContext primary && primary.primary_expression().variable_identifier() != null) {
            var name = primary.primary_expression().variable_identifier().IDENTIFIER().getSymbol();
            if (!preprocessorDirectives.isMacro(name.getText(), name) && !Utils.nameVisible(ctx, structNames, name.getText())) {
                builder.addUnqualifiedFunctionCall(name.getText(), Utils.spanFromToken(name));
            }
        } else if (ctx.postfix_expression() instanceof MemberAccessContext member) {
            rewriteMember(member, count);
        }
    }

    @Override
    public void enterMemberAccess(MemberAccessContext ctx) {
        if (!enabled || ctx.getParent() instanceof FunctionCallContext call && call.postfix_expression() == ctx) {
            return;
        }
        if (!(ctx.postfix_expression() instanceof PrimaryContext target) || !target.getText().equals(moduleName) && !dependencies.contains(target.getText())) {
            return;
        }

        for (ParserRuleContext scope = ctx.getParent(); scope != null; scope = scope.getParent()) {
            String name = null;
            if (scope instanceof FunctionCallContext call && call.postfix_expression() instanceof PrimaryContext primary) {
                name = primary.getText();
            } else if (scope instanceof TypeConstructorContext call) {
                name = call.type_specifier().getText();
            }
            if (name != null && preprocessorDirectives.isMacro(name, scope.start)) {
                rewriteMember(ctx, -1);
                return;
            }
        }
    }

    private void rewriteMember(MemberAccessContext member, int count) {
        if (!(member.postfix_expression() instanceof PrimaryContext primary)
                || (primary.primary_expression().variable_identifier() == null && primary.primary_expression().module_keyword() == null)
                || member.field_selection().variable_identifier() == null) {
            return;
        }

        String module = primary.getText();
        String name = member.field_selection().getText();
        if ("length".equals(name) && count == 0 && !module.equals(moduleName) && !dependencies.contains(module)) {
            return;
        }

        var reference = new KSMLFileContext.ModuleMemberReference(module, name, Utils.spanFromToken(member.start), functionVersion, count);
        builder.addModuleMemberReference(reference);
        functionReferences.add(reference);
        rewriter.replace(member.start, member.stop, Utils.synthesizeModuleMemberName(module, name));
    }

    @Override
    public TokenStreamRewriter getRewriter() {
        return rewriter;
    }
}
