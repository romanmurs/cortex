package dev.cortex.java;

import com.sun.source.tree.*;
import com.sun.source.util.*;

import dev.cortex.model.*;

import java.net.URI;
import java.util.*;
import java.util.stream.Collectors;

import javax.lang.model.element.*;
import javax.lang.model.type.*;
import javax.lang.model.util.*;

/**
 * Short-lived, typed view over a compiler task. AST and compiler elements never enter the graph.
 */
public final class JavaContext {
    public record Symbol(Element element, TreePath path, Source source, Node node) {}

    public record Call(
            Symbol caller,
            ExpressionTree tree,
            String method,
            int arity,
            TypeMirror receiver,
            Element variable,
            ExecutableElement target,
            boolean complete,
            boolean self,
            String detail) {
        public String relation() {
            return caller.node.kind().equals("TEST") ? "TEST_REFERENCES" : "CALLS";
        }
    }

    private final Source sample;
    private final Map<URI, Source> sources;
    private final Map<String, Node> nodes;
    private final List<Edge> edges;
    private final List<Diagnostic> diagnostics;
    private final Map<Element, Symbol> declarations = new LinkedHashMap<>();
    private final Trees trees;
    private final Types types;
    private final Elements elements;
    private final Set<String> duplicateNames = new TreeSet<>();
    private final Map<String, NavigableSet<Long>> errors;

    JavaContext(
            JavacTask task,
            Source sample,
            Map<URI, Source> sources,
            Map<String, Node> nodes,
            List<Edge> edges,
            List<Diagnostic> diagnostics,
            Map<String, NavigableSet<Long>> errors) {
        this.sample = sample;
        this.sources = sources;
        this.nodes = nodes;
        this.edges = edges;
        this.diagnostics = diagnostics;
        this.errors = errors;
        this.trees = Trees.instance(task);
        this.types = task.getTypes();
        this.elements = task.getElements();
    }

    public Trees trees() {
        return trees;
    }

    public Types types() {
        return types;
    }

    public Elements elements() {
        return elements;
    }

    public Collection<Symbol> symbols() {
        return declarations.values();
    }

    public Symbol symbol(Element e) {
        return declarations.get(e);
    }

    public boolean own(Symbol s) {
        return sample.module().equals(s.source.module())
                && sample.sourceSet().equals(s.source.sourceSet());
    }

    public int line(Symbol s, Tree tree) {
        var unit = s.path.getCompilationUnit();
        long offset = trees.getSourcePositions().getStartPosition(unit, tree);
        return offset < 0 ? s.node.line() : (int) unit.getLineMap().getLineNumber(offset);
    }

    public void add(Node n) {
        nodes.putIfAbsent(n.id(), n);
    }

    public void annotate(Symbol s, Map<String, String> attrs) {
        if (!own(s)) return;
        var n = nodes.get(s.node.id());
        var combined = new TreeMap<>(n.attrs());
        combined.putAll(attrs);
        nodes.put(
                n.id(),
                new Node(n.id(), n.kind(), n.name(), n.module(), n.path(), n.line(), combined));
    }

    public void link(
            String from,
            String to,
            String kind,
            String status,
            Symbol site,
            Tree tree,
            String detail) {
        if (own(site))
            edges.add(
                    new Edge(from, to, kind, status, site.source.path(), line(site, tree), detail));
    }

    public void problem(Symbol site, Tree tree, String code, String message) {
        if (own(site))
            diagnostics.add(new Diagnostic(code, site.source.path(), line(site, tree), message));
    }

    /** Prefer a resolved annotation type, otherwise require an exact import or a qualified name. */
    public String annotationName(Symbol owner, AnnotationTree annotation) {
        var unit = owner.path.getCompilationUnit();
        var syntax = annotation.getAnnotationType();
        var path = TreePath.getPath(owner.path, syntax);
        var type = path == null ? null : trees.getTypeMirror(path);
        if (type instanceof DeclaredType declared && type.getKind() != TypeKind.ERROR)
            return ((TypeElement) declared.asElement()).getQualifiedName().toString();
        return imported(unit, syntax.toString());
    }

    public static String imported(CompilationUnitTree unit, String simple) {
        if (simple.contains(".")) return simple;
        Set<String> matches = new HashSet<>();
        for (var imp : unit.getImports()) {
            String name = imp.getQualifiedIdentifier().toString();
            if (name.endsWith("." + simple)) matches.add(name);
        }
        return matches.size() == 1 ? matches.iterator().next() : simple;
    }

    public String signature(List<? extends TypeMirror> parameters, boolean shortForm) {
        return parameters.stream()
                .map(t -> types.erasure(t).toString())
                .map(t -> shortForm ? simple(t) : t)
                .collect(Collectors.joining(",", "(", ")"));
    }

    public static String simple(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }

    public static boolean incomplete(TypeMirror t) {
        if (t == null || t.getKind() == TypeKind.ERROR) return true;
        if (t instanceof ArrayType a) return incomplete(a.getComponentType());
        if (t instanceof DeclaredType d)
            return d.getTypeArguments().stream().anyMatch(JavaContext::incomplete);
        return false;
    }

    private boolean partial(ExecutableElement m) {
        return m.getParameters().stream().anyMatch(p -> incomplete(p.asType()));
    }

    private String typeId(Source src, TypeElement type) {
        return src.module() + ":" + src.sourceSet() + ":" + type.getQualifiedName();
    }

    void index(List<CompilationUnitTree> units, JavaContributor contributor) {
        var names = new HashSet<String>();
        for (var unit : units)
            for (var decl : unit.getTypeDecls())
                if (decl instanceof ClassTree c) {
                    var fqn =
                            (unit.getPackageName() == null ? "" : unit.getPackageName() + ".")
                                    + c.getSimpleName();
                    if (!names.add(fqn)) duplicateNames.add(fqn);
                }
        for (String name : duplicateNames)
            diagnostics.add(
                    new Diagnostic(
                            "DUPLICATE_VISIBLE_TYPE",
                            sample.path(),
                            1,
                            "Multiple visible source roots declare " + name));
        for (var unit : units) {
            var source = sources.get(unit.getSourceFile().toUri());
            if (source.module().equals(sample.module())
                    && source.sourceSet().equals(sample.sourceSet())
                    && unit.getImports().stream()
                            .anyMatch(
                                    i ->
                                            i.getQualifiedIdentifier()
                                                    .toString()
                                                    .startsWith("lombok.")))
                diagnostics.add(
                        new Diagnostic(
                                "LOMBOK_NOT_GENERATED",
                                source.path(),
                                1,
                                "Annotation processing is disabled"));
            new DeclarationScanner(source).scan(unit, null);
        }
        for (var s : symbols()) {
            if (!own(s)) continue;
            var parent = symbol(s.element.getEnclosingElement());
            if (parent != null)
                link(
                        parent.node.id(),
                        s.node.id(),
                        "DECLARES",
                        "DECLARED",
                        s,
                        s.path.getLeaf(),
                        "Java declaration");
            if (s.element instanceof TypeElement type) {
                if (type.getEnclosingElement() instanceof PackageElement pkg && !pkg.isUnnamed()) {
                    String name = pkg.getQualifiedName().toString();
                    String id = s.source.module() + ":" + s.source.sourceSet() + ":package:" + name;
                    add(
                            new Node(
                                    id,
                                    "PACKAGE",
                                    name,
                                    s.source.module(),
                                    s.source.path(),
                                    line(s, s.path.getCompilationUnit().getPackageName()),
                                    Map.of("sourceSet", s.source.sourceSet())));
                    link(
                            id,
                            s.node.id(),
                            "DECLARES",
                            "DECLARED",
                            s,
                            s.path.getLeaf(),
                            "Top-level type");
                }
                for (var component : type.getRecordComponents()) {
                    if (symbol(component.getAccessor()) != null) continue;
                    var name = component.getSimpleName().toString();
                    String id = s.node.id() + "#" + name + "()";
                    var field = nodes.get(s.node.id() + "#" + name);
                    add(
                            new Node(
                                    id,
                                    "METHOD",
                                    s.node.name() + "." + name + "()",
                                    s.source.module(),
                                    s.source.path(),
                                    field == null ? s.node.line() : field.line(),
                                    Map.of("recordAccessor", "true")));
                    link(
                            s.node.id(),
                            id,
                            "DECLARES",
                            "DECLARED",
                            s,
                            s.path.getLeaf(),
                            "Record component accessor");
                }
                for (var base : types.directSupertypes(type.asType())) {
                    var target = symbol(types.asElement(base));
                    if (target != null && !incomplete(base))
                        link(
                                s.node.id(),
                                target.node.id(),
                                "IMPLEMENTS",
                                "DECLARED",
                                s,
                                s.path.getLeaf(),
                                base.toString());
                }
            } else if (s.node.kind().equals("TEST") && parent != null) {
                // Naming is a hint, never a call or an assertion about test coverage.
                String subject = parent.node.attrs().get("owner").replaceFirst("(Tests?|IT)$", "");
                if (!subject.equals(parent.node.attrs().get("owner"))) {
                    var match = symbol(elements.getTypeElement(subject));
                    if (match != null && match.source.sourceSet().equals("main"))
                        annotate(s, Map.of("nameMatchOnly", match.node.id()));
                }
            } else if (s.element.getKind() == ElementKind.FIELD) {
                var target = symbol(types.asElement(s.element.asType()));
                if (target != null && !duplicateNames.contains(target.node.attrs().get("owner")))
                    link(
                            s.node.id(),
                            target.node.id(),
                            "REFERENCES",
                            "DECLARED",
                            s,
                            s.path.getLeaf(),
                            "Field type");
            }
        }
        contributor.contribute(this);
        for (var s : symbols()) {
            if (!own(s)
                    || !(s.path.getLeaf() instanceof MethodTree method)
                    || method.getBody() == null) continue;
            new Calls(s, contributor).scan(new TreePath(s.path, method.getBody()), null);
        }
    }

    private final class DeclarationScanner extends TreePathScanner<Void, Void> {
        final Source source;

        DeclarationScanner(Source source) {
            this.source = source;
        }

        @Override
        public Void visitClass(ClassTree tree, Void ignored) {
            if (tree.getSimpleName().isEmpty()) return null;
            if (trees.getElement(getCurrentPath()) instanceof TypeElement type) {
                declare(
                        type,
                        "TYPE",
                        typeId(source, type),
                        type.getSimpleName().toString(),
                        type,
                        false);
                return super.visitClass(tree, ignored);
            }
            return null;
        }

        @Override
        public Void visitMethod(MethodTree tree, Void ignored) {
            if (!(trees.getElement(getCurrentPath()) instanceof ExecutableElement method)
                    || !(method.getEnclosingElement() instanceof TypeElement owner)) return null;
            var unit = getCurrentPath().getCompilationUnit();
            if (trees.getSourcePositions().getEndPosition(unit, tree) < 0) return null;
            var params = method.getParameters().stream().map(Element::asType).toList();
            var kind = method.getKind() == ElementKind.CONSTRUCTOR ? "CONSTRUCTOR" : "METHOD";
            String id =
                    typeId(source, owner) + "#" + method.getSimpleName() + signature(params, false);
            var temp = new Symbol(method, getCurrentPath(), source, null);
            for (var a : tree.getModifiers().getAnnotations()) {
                var name = annotationName(temp, a);
                if (name.equals("org.junit.jupiter.api.Test")
                        || name.equals("org.junit.jupiter.params.ParameterizedTest")) kind = "TEST";
            }
            declare(
                    method,
                    kind,
                    id,
                    owner.getSimpleName() + "." + method.getSimpleName() + signature(params, true),
                    owner,
                    partial(method));
            return null;
        }

        @Override
        public Void visitVariable(VariableTree tree, Void ignored) {
            if (trees.getElement(getCurrentPath()) instanceof VariableElement field
                    && field.getKind().isField()
                    && field.getEnclosingElement() instanceof TypeElement owner)
                declare(
                        field,
                        "FIELD",
                        typeId(source, owner) + "#" + field.getSimpleName(),
                        owner.getSimpleName() + "." + field.getSimpleName(),
                        owner,
                        false);
            return null;
        }

        void declare(
                Element element,
                String kind,
                String id,
                String name,
                TypeElement owner,
                boolean partial) {
            var path = getCurrentPath();
            var unit = path.getCompilationUnit();
            Tree anchor =
                    path.getLeaf() instanceof MethodTree m && m.getReturnType() != null
                            ? m.getReturnType()
                            : path.getLeaf();
            long start = trees.getSourcePositions().getStartPosition(unit, anchor);
            if (start < 0) return;
            int line = (int) unit.getLineMap().getLineNumber(start);
            var attrs = new TreeMap<String, String>();
            attrs.put("owner", owner.getQualifiedName().toString());
            attrs.put("sourceSet", source.sourceSet());
            attrs.put("javaKind", element.getKind().name());
            if (path.getLeaf() instanceof MethodTree method) {
                // Keep the symbol's line anchored to its return type. The full declaration
                // includes annotations and modifiers. javac offsets index UTF-16 code units.
                long sourceStart = trees.getSourcePositions().getStartPosition(unit, method);
                long end = trees.getSourcePositions().getEndPosition(unit, method);
                if (sourceStart >= 0
                        && sourceStart <= start
                        && end > start
                        && end <= source.content().length()) {
                    attrs.put("sourceStart", Long.toString(sourceStart));
                    attrs.put("sourceEnd", Long.toString(end)); // exclusive
                    attrs.put(
                            "sourceStartLine",
                            Long.toString(unit.getLineMap().getLineNumber(sourceStart)));
                    attrs.put("endLine", Long.toString(unit.getLineMap().getLineNumber(end - 1)));
                }
            }
            if (element instanceof VariableElement) attrs.put("type", element.asType().toString());
            if (partial) {
                id += "@" + source.path() + ":" + start;
                attrs.put("partialSignature", "true");
            }
            var n = new Node(id, kind, name, source.module(), source.path(), line, attrs);
            var s = new Symbol(element, path, source, n);
            declarations.put(element, s);
            if (own(s)) add(n);
        }
    }

    private final class Calls extends TreePathScanner<Void, Void> {
        final Symbol caller;
        final JavaContributor contributor;

        Calls(Symbol caller, JavaContributor contributor) {
            this.caller = caller;
            this.contributor = contributor;
        }

        @Override
        public Void visitClass(ClassTree c, Void unused) {
            return null;
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree tree, Void unused) {
            if (trees.getSourcePositions().getEndPosition(caller.path.getCompilationUnit(), tree)
                    < 0) return null;
            var select = tree.getMethodSelect();
            if (select instanceof MemberSelectTree m) {
                var expr = m.getExpression();
                var p = new TreePath(new TreePath(getCurrentPath(), select), expr);
                emit(
                        tree,
                        m.getIdentifier().toString(),
                        tree.getArguments(),
                        trees.getTypeMirror(p),
                        trees.getElement(p),
                        expr instanceof IdentifierTree i && i.getName().contentEquals("this"));
            } else
                emit(
                        tree,
                        select.toString(),
                        tree.getArguments(),
                        caller.element.getEnclosingElement().asType(),
                        null,
                        true);
            return super.visitMethodInvocation(tree, unused);
        }

        @Override
        public Void visitNewClass(NewClassTree tree, Void unused) {
            emit(
                    tree,
                    "<init>",
                    tree.getArguments(),
                    trees.getTypeMirror(getCurrentPath()),
                    null,
                    false);
            return super.visitNewClass(tree, unused);
        }

        void emit(
                ExpressionTree expr,
                String method,
                List<? extends ExpressionTree> args,
                TypeMirror receiver,
                Element variable,
                boolean self) {
            var unit = caller.path.getCompilationUnit();
            long start = trees.getSourcePositions().getStartPosition(unit, expr);
            long end = trees.getSourcePositions().getEndPosition(unit, expr);
            if (start < 0 || end < 0) return;
            var issues = errors.get(caller.source.path());
            Long first = issues == null ? null : issues.ceiling(start);
            boolean damaged = first != null && first < end;
            var called =
                    trees.getElement(getCurrentPath()) instanceof ExecutableElement m ? m : null;
            var detail =
                    method
                            + "/"
                            + args.size()
                            + " column="
                            + unit.getLineMap().getColumnNumber(start);
            if (!duplicateNames.isEmpty()
                    && receiver != null
                    && duplicateNames.contains(types.erasure(receiver).toString())) {
                link(
                        caller.node.id(),
                        "",
                        caller.node.kind().equals("TEST") ? "TEST_REFERENCES" : "CALLS",
                        "UNRESOLVED",
                        caller,
                        expr,
                        detail + " duplicate receiver type");
                return;
            }
            boolean complete =
                    !damaged
                            && called != null
                            && !partial(called)
                            && !incomplete(receiver)
                            && args.stream()
                                    .noneMatch(
                                            a ->
                                                    incomplete(
                                                            trees.getTypeMirror(
                                                                    new TreePath(
                                                                            getCurrentPath(), a))));
            var call =
                    new Call(
                            caller,
                            expr,
                            method,
                            args.size(),
                            receiver,
                            variable,
                            called,
                            complete,
                            self,
                            detail);
            if (contributor.onCall(JavaContext.this, call)) return;
            var target = symbol(called);
            if (target != null) {
                link(
                        caller.node.id(),
                        target.node.id(),
                        call.relation(),
                        complete ? "RESOLVED" : "CANDIDATE",
                        caller,
                        expr,
                        detail);
            } else if (complete
                    && called.getEnclosingElement() instanceof TypeElement owner
                    && symbol(owner) == null) {
                var params = called.getParameters().stream().map(Element::asType).toList();
                var id =
                        "external:"
                                + owner.getQualifiedName()
                                + "#"
                                + method
                                + signature(params, false);
                add(
                        new Node(
                                id,
                                "METHOD",
                                owner.getSimpleName() + "." + method + signature(params, true),
                                caller.source.module(),
                                caller.source.path(),
                                line(caller, expr),
                                Map.of(
                                        "external",
                                        "true",
                                        "owner",
                                        owner.getQualifiedName().toString())));
                link(caller.node.id(), id, call.relation(), "RESOLVED", caller, expr, detail);
            } else if (complete
                    && called.getEnclosingElement() instanceof TypeElement owner
                    && owner.getRecordComponents().stream()
                            .anyMatch(c -> called.equals(c.getAccessor()))) {
                var id = symbol(owner).node.id() + "#" + method + "()";
                link(caller.node.id(), id, call.relation(), "RESOLVED", caller, expr, detail);
            } else if (called != null
                    && called.getKind() == ElementKind.CONSTRUCTOR
                    && symbol(called.getEnclosingElement()) != null) {
                link(
                        caller.node.id(),
                        symbol(called.getEnclosingElement()).node.id(),
                        call.relation(),
                        complete ? "RESOLVED" : "CANDIDATE",
                        caller,
                        expr,
                        detail);
            } else {
                link(caller.node.id(), "", call.relation(), "UNRESOLVED", caller, expr, detail);
            }
        }
    }
}
