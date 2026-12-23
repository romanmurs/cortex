package dev.cortex.spring;

import static dev.cortex.spring.SpringFacts.*;

import com.sun.source.tree.*;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;

import dev.cortex.java.JavaContext;
import dev.cortex.java.JavaContext.*;

import java.util.*;

import javax.lang.model.element.*;
import javax.lang.model.type.*;

/** Inference is scoped to the exact field or parameter receiving a bean. */
final class Injection {
    private static final Set<String> STEREOTYPES =
            Set.of(
                    STEREOTYPE + "Component",
                    STEREOTYPE + "Service",
                    STEREOTYPE + "Controller",
                    STEREOTYPE + "Repository",
                    CONTEXT + "Configuration",
                    WEB + "RestController");

    private record Bean(
            Symbol source,
            TypeElement type,
            Set<String> names,
            boolean conditional,
            boolean primary) {}

    private record Site(
            Symbol declaration,
            VariableTree point,
            TypeMirror required,
            String qualifier,
            List<Bean> options) {}

    private final List<Bean> beans = new ArrayList<>();
    private final Set<TypeElement> managed = new LinkedHashSet<>();
    private final Map<Element, Site> injected = new HashMap<>();

    void registerBean(JavaContext ctx, Symbol source, Map<String, AnnotationTree> annotations) {
        boolean factory = source.element() instanceof ExecutableElement;
        TypeElement type;
        String name;
        AnnotationTree marker;
        if (factory) {
            var method = (ExecutableElement) source.element();
            if (!(method.getReturnType() instanceof DeclaredType declared)
                    || declared.getKind() == TypeKind.ERROR) {
                ctx.problem(
                        source,
                        source.path().getLeaf(),
                        "UNRESOLVED_BEAN",
                        "Cannot determine factory return type");
                return;
            }
            type = (TypeElement) declared.asElement();
            name = method.getSimpleName().toString();
            marker = annotations.get(CONTEXT + "Bean");
        } else {
            type = (TypeElement) source.element();
            marker =
                    annotations.entrySet().stream()
                            .filter(e -> STEREOTYPES.contains(e.getKey()))
                            .map(Map.Entry::getValue)
                            .findFirst()
                            .orElse(null);
            if (marker == null || type.getModifiers().contains(Modifier.ABSTRACT)) return;
            managed.add(type);
            name = java.beans.Introspector.decapitalize(type.getSimpleName().toString());
        }

        Set<String> names = new LinkedHashSet<>();
        var args = arguments(marker);
        for (var expr : values(args.getOrDefault("name", args.get("value")))) {
            var literal = literal(expr);
            if (literal != null && !literal.isBlank()) names.add(literal);
        }
        if (names.isEmpty()) names.add(name);
        String qualifier = qualifier(annotations);
        if (!qualifier.isBlank()) names.add(qualifier);
        boolean conditional =
                factory
                        || annotations.keySet().stream()
                                .anyMatch(
                                        a ->
                                                a.equals(CONTEXT + "Profile")
                                                        || a.equals(CONTEXT + "Conditional")
                                                        || a.startsWith(
                                                                "org.springframework.boot.autoconfigure.condition.Conditional"));
        boolean primary = annotations.containsKey(CONTEXT + "Primary");
        beans.add(new Bean(source, type, names, conditional, primary));
        ctx.annotate(
                source,
                Map.of(
                        "bean",
                        String.join(",", names),
                        "conditional",
                        Boolean.toString(conditional),
                        "primary",
                        Boolean.toString(primary),
                        "beanType",
                        type.getQualifiedName().toString()));
    }

    private static String qualifier(Map<String, AnnotationTree> annotations) {
        var q = annotations.get(BEANS + "Qualifier");
        return q == null
                ? ""
                : Objects.requireNonNullElse(literal(arguments(q).get("value")), "<unresolved>");
    }

    void discover(JavaContext ctx) {
        for (var owner : managed) {
            var constructors = new ArrayList<Symbol>();
            for (var member : owner.getEnclosedElements()) {
                var sym = ctx.symbol(member);
                if (sym == null || !ctx.own(sym)) continue;
                if (member.getKind() == ElementKind.CONSTRUCTOR) constructors.add(sym);
                if (member.getKind() == ElementKind.FIELD
                        && annotations(ctx, sym).containsKey(BEANS + "Autowired"))
                    registerSite(
                            ctx,
                            sym,
                            (VariableTree) sym.path().getLeaf(),
                            (VariableElement) member);
            }
            if (constructors.size() > 1)
                constructors.removeIf(c -> !annotations(ctx, c).containsKey(BEANS + "Autowired"));
            if (constructors.size() == 1) constructor(ctx, constructors.getFirst());
        }
    }

    private void registerSite(
            JavaContext ctx, Symbol source, VariableTree param, VariableElement variable) {
        var required = variable.asType();
        if (!(required instanceof DeclaredType declared)) return;
        var q = qualifier(annotations(ctx, source, param.getModifiers()));
        var candidates =
                beans.stream()
                        .filter(
                                b ->
                                        declared.getKind() != TypeKind.ERROR
                                                && ctx.types()
                                                        .isAssignable(b.type.asType(), required))
                        .filter(
                                b ->
                                        q.isEmpty()
                                                || (b.names.contains(q)
                                                        && !q.equals("<unresolved>")))
                        .toList();
        var site = new Site(source, param, required, q, candidates);
        injected.put(variable, site);
        String from = source.node().id();
        for (Bean b : candidates)
            ctx.link(
                    from,
                    b.source.node().id(),
                    "DEPENDS_ON",
                    "CANDIDATE",
                    source,
                    param,
                    reason(ctx, site, b));
        if (candidates.isEmpty()) {
            var referenced = ctx.symbol(declared.asElement());
            if (referenced != null && referenced.node().attrs().get("javaKind").equals("INTERFACE"))
                ctx.link(
                        from,
                        referenced.node().id(),
                        "DEPENDS_ON",
                        "DECLARED",
                        source,
                        param,
                        "Injection type, implementation unknown");
            else
                ctx.link(
                        from,
                        "",
                        "DEPENDS_ON",
                        "UNRESOLVED",
                        source,
                        param,
                        "No visible bean for " + required);
        }
    }

    private void constructor(JavaContext ctx, Symbol source) {
        MethodTree tree = (MethodTree) source.path().getLeaf();
        var constructor = (ExecutableElement) source.element();
        if (tree.getBody() == null) return;
        var parameters = constructor.getParameters();
        for (int i = 0; i < Math.min(parameters.size(), tree.getParameters().size()); i++)
            registerSite(ctx, source, tree.getParameters().get(i), parameters.get(i));

        // Use variable identity, not spelling. A local variable hiding a field must not dispatch
        // via that field.
        var seen = new HashSet<Element>();
        new TreePathScanner<Void, Void>() {
            @Override
            public Void visitClass(ClassTree tree, Void v) {
                return null;
            }

            @Override
            public Void visitAssignment(AssignmentTree assignment, Void v) {
                var path = getCurrentPath();
                var left = ctx.trees().getElement(new TreePath(path, assignment.getVariable()));
                var right = ctx.trees().getElement(new TreePath(path, assignment.getExpression()));
                if (left != null
                        && left.getKind() == ElementKind.FIELD
                        && left.getEnclosingElement().equals(constructor.getEnclosingElement())) {
                    if (seen.add(left) && parameters.contains(right) && injected.containsKey(right))
                        injected.put(left, injected.get(right));
                    else injected.remove(left);
                }
                return super.visitAssignment(assignment, v);
            }
        }.scan(new TreePath(source.path(), tree.getBody()), null);
    }

    private static String reason(JavaContext ctx, Site site, Bean bean) {
        var declaration = site.declaration.source();
        return "spring.injection="
                + declaration.path()
                + ":"
                + ctx.line(site.declaration, site.point)
                + " bean="
                + bean.source.source().path()
                + ":"
                + bean.source.node().line()
                + " qualifier="
                + site.qualifier
                + " primary="
                + bean.primary
                + " conditional="
                + bean.conditional
                + " options="
                + site.options.size();
    }

    void onCall(JavaContext ctx, Call call) {
        if (call.target() == null
                || call.variable() == null
                || !(call.receiver() instanceof DeclaredType receiver)
                || !receiver.asElement().getKind().isInterface()) return;
        if (!(call.tree() instanceof MethodInvocationTree invocation)
                || !(invocation.getMethodSelect() instanceof MemberSelectTree select)) return;
        var target = select.getExpression();
        if (!(target instanceof IdentifierTree
                || target instanceof MemberSelectTree field
                        && field.getExpression() instanceof IdentifierTree id
                        && id.getName().contentEquals("this"))) return;
        Site site = injected.get(call.variable());
        if (site == null) return;
        for (var bean : site.options) {
            if (bean.type.getKind().isInterface()) {
                ctx.link(
                        call.caller().node().id(),
                        bean.source.node().id(),
                        "MAY_DISPATCH_TO",
                        "CANDIDATE",
                        call.caller(),
                        call.tree(),
                        call.detail() + " " + reason(ctx, site, bean) + " implementation unknown");
                continue;
            }
            for (var member : ctx.elements().getAllMembers(bean.type)) {
                if (!(member instanceof ExecutableElement method)
                        || !method.getSimpleName().contentEquals(call.method())
                        || !ctx.elements().overrides(method, call.target(), bean.type)) continue;
                var implementation = ctx.symbol(method);
                if (implementation == null) continue;
                boolean follow =
                        call.complete()
                                && site.options.size() == 1
                                && !bean.conditional
                                && !JavaContext.incomplete(site.required)
                                && !implementation.node().attrs().containsKey("partialSignature");
                String detail = call.detail() + " " + reason(ctx, site, bean) + " auto=" + follow;
                ctx.link(
                        call.caller().node().id(),
                        implementation.node().id(),
                        "MAY_DISPATCH_TO",
                        "CANDIDATE",
                        call.caller(),
                        call.tree(),
                        detail);
            }
        }
    }
}
