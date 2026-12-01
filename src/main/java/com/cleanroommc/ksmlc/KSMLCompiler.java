package com.cleanroommc.ksmlc;

import com.cleanroommc.ksmlc.glsl.grammar.GLSLLexer;
import com.cleanroommc.ksmlc.glsl.grammar.GLSLParser;
import com.cleanroommc.ksmlc.glsl.grammar.KSMLLexer;
import com.cleanroommc.ksmlc.glsl.grammar.KSMLParser;
import org.antlr.v4.runtime.*;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.ParseTreeWalker;
import org.jspecify.annotations.Nullable;

import java.io.PrintStream;
import java.util.*;
import java.util.function.Function;

public class KSMLCompiler {

    private final SourceFile glslSource;
    private final SourceFile[] ksmlSources;
    private final String[] features;
    private final LineDirectiveMode lineDirectiveMode;

    private List<SourceFile> lastSources = List.of();

    public KSMLCompiler(
            SourceFile glslSource,
            SourceFile[] ksmlSources,
            String @Nullable [] features) {

        this(glslSource, ksmlSources, features, LineDirectiveMode.AUTO);
    }

    public KSMLCompiler(
            SourceFile glslSource,
            SourceFile[] ksmlSources,
            String @Nullable [] features,
            LineDirectiveMode lineDirectiveMode) {

        this.glslSource = Objects.requireNonNull(glslSource, "glslSource");
        this.ksmlSources = Objects.requireNonNull(ksmlSources, "ksmlSources").clone();
        this.features = features == null ? new String[0] : features.clone();
        this.lineDirectiveMode = Objects.requireNonNull(lineDirectiveMode, "lineDirectiveMode");
    }

    public String compile() {
        return compile(System.err, true);
    }

    public String compile(PrintStream diagnosticStream, boolean enableColor) {
        Objects.requireNonNull(diagnosticStream, "diagnosticStream");
        var contexts = new ArrayList<KSMLFileContext>(ksmlSources.length);
        var sources = new ArrayList<SourceFile>();
        lastSources = Collections.unmodifiableList(sources);
        var enabledFeatures = Set.copyOf(Arrays.asList(features));
        var modules = new HashSet<String>();
        var moduleRewriters = new HashMap<String, TokenStreamRewriter>();

        for (SourceFile input : ksmlSources) {
            sources.add(SourceFile.fromString(input.fileName(), input.source()));
        }
        var shader = SourceFile.fromString(glslSource.fileName(), glslSource.source());
        sources.add(shader);

        var parsedShader = parseSource(
                shader,
                GLSLLexer::new,
                GLSLParser::new,
                GLSLParser::translation_unit,
                GLSLLexer.PREPROCESSOR_DIRECTIVE,
                GeneralErrorListener::new);

        failOnErrors(sources, diagnosticStream, enableColor);

        int shaderVersion = 110;
        for (var directive : parsedShader.tree().compiler_directive()) {
            var version = directive.version_directive();
            if (version != null) {
                var parsedVersion = GLVersion.parse(shader, version.number().getText(),
                        version.profile() == null ? null : version.profile().getText(),
                        Utils.spanFromToken(version.start), true);
                if (parsedVersion != null) {
                    shaderVersion = parsedVersion.number();
                }
                break;
            }
        }

        failOnErrors(sources, diagnosticStream, enableColor);

        int lineOffset = lineDirectiveMode.lineOffset(shaderVersion);

        for (int fileId = 0; fileId < ksmlSources.length; fileId++) {
            SourceFile source = sources.get(fileId);
            var contextBuilder = new KSMLFileContext.Builder(source);
            var parsed = parseSource(
                    source,
                    KSMLLexer::new,
                    KSMLParser::new,
                    KSMLParser::ksmlTranslationUnit,
                    KSMLLexer.PREPROCESSOR_DIRECTIVE,
                    GeneralErrorListener::new);

            if (source.reportBuilder().containsError()) {
                continue;
            }

            new ParseTreeWalker().walk(new KSMLRewriteListener(parsed.rewriter(), source, contextBuilder,
                    fileId, enabledFeatures, lineOffset, parsed.preprocessorDirectives()), parsed.tree());

            if (source.reportBuilder().containsError()) {
                continue;
            }

            var context = contextBuilder.build(parsed.rewriter().getText());
            if (!modules.add(context.moduleName)) {
                Utils.error(source, Utils.sourcePosition(source, 1, 0, 1),
                        "Duplicate module \"%s\"", context.moduleName);
            }

            contexts.add(context);
            moduleRewriters.put(context.moduleName, parsed.rewriter());
        }

        failOnErrors(sources, diagnosticStream, enableColor);

        var selected = new ArrayList<KSMLFileContext>();
        var postBuilder = new GLSLPostStrippingContext.Builder();
        var shaderListener = new GLSLRewriteListener(parsedShader.rewriter(), shader, contexts,
                selected, postBuilder, ksmlSources.length, lineOffset, parsedShader.preprocessorDirectives());
        new ParseTreeWalker().walk(shaderListener, parsedShader.tree());
        var strippedGLSL = parsedShader.rewriter().getText();

        var requiredFunctions = selectFunctions(selected, shaderListener.referencedFunctions);
        new KSMLChecker(selected, requiredFunctions).check();

        failOnErrors(sources, diagnosticStream, enableColor);

        sources.forEach(source -> source.printDiagnostics(diagnosticStream, enableColor));

        var result = new StringBuilder();
        assembleGLSLVersion(postBuilder.build(), result);
        injectFileIdMappingComment(sources, result);
        var exportedFunctions = new HashMap<String, Set<String>>();
        for (var reference : shaderListener.referencedFunctions) {
            exportedFunctions.computeIfAbsent(reference.module(), key -> new HashSet<>()).add(reference.memberName());
        }
        assembleKSMLModuleHeaders(selected, requiredFunctions, result);
        assembleKSMLModuleBodies(selected, requiredFunctions, moduleRewriters, result);
        assembleKSMLExportedStubs(selected, exportedFunctions, result);
        result.append("/* GLSL SHADER PRE-DEFINITIONS END */\n\n");
        result.append(strippedGLSL.stripLeading());
        return result.toString();
    }

    public List<SourceFile> getSources() {
        return lastSources;
    }

    private void failOnErrors(List<SourceFile> sources, PrintStream diagnosticStream, boolean enableColor) {
        if (sources.stream().anyMatch(source -> source.reportBuilder().containsError())) {
            sources.forEach(source -> source.printDiagnostics(diagnosticStream, enableColor));
            throw new KSMLCompilationException(sources);
        }
    }

    private void injectFileIdMappingComment(final List<SourceFile> sources, final StringBuilder builder) {
        var fileIds = new ArrayList<Integer>(sources.size());
        for (int id = 0; id < sources.size(); id++) {
            fileIds.add(id);
        }
        fileIds.sort(Comparator.comparing((Integer id) -> sources.get(id).fileName()).thenComparingInt(Integer::intValue));
        builder.append("/* File Mapping:\n");
        for (int id : fileIds) {
            String fileName = sources.get(id).fileName().replace("*/", "* /");
            builder.append(String.format(" * %s <-> %d\n", fileName, id));
        }
        builder.append(" */\n");
    }

    private void assembleGLSLVersion(final GLSLPostStrippingContext ctx, final StringBuilder builder) {
        if (ctx.version != null) {
            builder.append("#version ").append(ctx.version);
            if (ctx.versionProfile != null) {
                builder.append(' ').append(ctx.versionProfile);
            }
            builder.append('\n');
        }
        builder.append(ctx.extensions);
        if (ctx.version != null || !ctx.extensions.isEmpty()) {
            builder.append('\n');
        }
        builder.append("/* GLSL SHADER PRE-DEFINITIONS BEGIN */\n");
    }

    private Map<String, Set<String>> selectFunctions(
            List<KSMLFileContext> contexts,
            List<KSMLFileContext.ModuleMemberReference> shaderReferences) {

        var modules = new HashMap<String, KSMLFileContext>();
        var required = new HashMap<String, Set<String>>();
        var pending = new ArrayDeque<>(shaderReferences);

        for (var ctx : contexts) {
            modules.put(ctx.moduleName, ctx);
            required.put(ctx.moduleName, new HashSet<>());
            var bodyReferences = new HashSet<KSMLFileContext.ModuleMemberReference>();
            for (var body : ctx.functionBodies) {
                bodyReferences.addAll(body.references());
            }
            for (var reference : ctx.moduleMemberReferences) {
                if (!bodyReferences.contains(reference)) {
                    pending.add(reference);
                }
            }
        }

        while (!pending.isEmpty()) {
            var reference = pending.removeFirst();
            var functions = required.get(reference.module());
            if (functions != null && functions.add(reference.memberName())) {
                for (var body : modules.get(reference.module()).functionBodies) {
                    if (body.name().equals(reference.memberName())) {
                        pending.addAll(body.references());
                    }
                }
            }
        }

        return required;
    }

    // Responsible for assembling KSML module's functions as function prototypes first so circular
    // dependencies can be properly resolved on assembled GLSL shader code.
    private void assembleKSMLModuleHeaders(
            List<KSMLFileContext> contexts,
            Map<String, Set<String>> requiredFunctions,
            StringBuilder builder) {

        for (var ctx : contexts) {
            var required = requiredFunctions.get(ctx.moduleName);
            if (required.isEmpty()) {
                continue;
            }

            var glProfile = ctx.glProfile;
            if (glProfile == null && Integer.parseInt(ctx.glVersion) >= 150) {
                glProfile = "core";
            }

            builder.append(String.format("/* MODULE \"%s\" PROTOTYPE DEFINITIONS */\n", ctx.moduleName));
            builder.append("/* MODULE GL_VERSION: ").append(ctx.glVersion);
            if (glProfile != null) {
                builder.append(' ').append(glProfile);
            }
            builder.append(" */\n");
            builder.append("/* AUTO-GENERATED PROTOTYPES */\n\n");
            for (int i = 0; i < ctx.functions.size(); i++) {
                if (required.contains(ctx.functions.get(i).name())) {
                    builder.append(ctx.declarationPrototypes.get(i)).append(";\n");
                }
            }
            builder.append('\n');
        }
    }

    private void assembleKSMLModuleBodies(
            List<KSMLFileContext> contexts,
            Map<String, Set<String>> requiredFunctions,
            Map<String, TokenStreamRewriter> moduleRewriters,
            StringBuilder builder) {

        for (var ctx : contexts) {
            var rewriter = moduleRewriters.get(ctx.moduleName);
            var tokens = rewriter.getTokenStream();
            for (var body : ctx.functionBodies) {
                if (requiredFunctions.get(ctx.moduleName).contains(body.name())) {
                    continue;
                }

                int start = body.startToken();
                int stop = body.stopToken();
                while (stop + 1 < tokens.size() && tokens.get(stop + 1).getText().isBlank()) {
                    stop++;
                }
                for (int i = start; i <= stop; i++) {
                    if (tokens.get(i).getType() == KSMLLexer.PREPROCESSOR_DIRECTIVE) {
                        if (start < i) {
                            rewriter.delete(start, i - 1);
                        }
                        start = i + 1;
                    }
                }
                if (start <= stop) {
                    rewriter.delete(start, stop);
                }
            }
            String body = rewriter.getText().stripLeading();
            if (!body.isBlank()) {
                builder.append(String.format("/* MODULE \"%s\" DEFINITIONS */\n\n", ctx.moduleName));
                builder.append(body).append('\n');
            }
        }
    }

    private void assembleKSMLExportedStubs(
            List<KSMLFileContext> contexts,
            Map<String, Set<String>> exportedFunctions,
            StringBuilder builder) {

        boolean started = false;
        for (var ctx : contexts) {
            var required = exportedFunctions.getOrDefault(ctx.moduleName, Set.of());
            int wrapper = 0;
            for (var function : ctx.functions) {
                if (function.exported()) {
                    if (required.contains(function.name())) {
                        if (!started) {
                            builder.append("/* EXPORTED STUB */\n\n");
                            started = true;
                        }
                        builder.append(ctx.exportedWrappers.get(wrapper)).append('\n');
                    }
                    wrapper++;
                }
            }
        }
    }

    private <LE extends Lexer, PA extends Parser, EL extends BaseErrorListener, T extends ParseTree> ParsedSource<T> parseSource(
            SourceFile source,
            Function<CharStream, LE> lexerCtor,
            Function<TokenStream, PA> parserCtor,
            Function<PA, T> topRuleApplier,
            int directiveType,
            Function<SourceFile, EL> errorListener) {

        CharStream sourceStream = new ANTLRInputStream(source.source().toCharArray(), source.source().length());
        LE lexer = lexerCtor.apply(sourceStream);
        CommonTokenStream tokenStream = new CommonTokenStream(lexer);
        PA parser = parserCtor.apply(tokenStream);
        lexer.removeErrorListeners();
        lexer.addErrorListener(errorListener.apply(source));
        parser.removeErrorListeners();
        parser.addErrorListener(errorListener.apply(source));
        tokenStream.fill();
        var rewriter = new TokenStreamRewriter(tokenStream);
        var preprocessorDirectives = new PreprocessorDirectives(source, rewriter, directiveType);
        T parseTree = topRuleApplier.apply(parser);
        return new ParsedSource<>(rewriter, parseTree, preprocessorDirectives);
    }

    private record ParsedSource<T extends ParseTree>(TokenStreamRewriter rewriter, T tree, PreprocessorDirectives preprocessorDirectives) {
    }
}
