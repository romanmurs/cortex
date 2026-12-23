package dev.cortex.spring;

import com.sun.source.tree.*;

import dev.cortex.java.*;
import dev.cortex.java.JavaContext.*;

import java.util.*;

import javax.lang.model.element.*;

final class SpringFacts implements JavaContributor {
    static final String WEB = "org.springframework.web.bind.annotation.";
    static final String STEREOTYPE = "org.springframework.stereotype.";
    static final String CONTEXT = "org.springframework.context.annotation.";
    static final String TRANSACTIONAL = "org.springframework.transaction.annotation.Transactional";
    static final String BEANS = "org.springframework.beans.factory.annotation.";

    private final Repositories repositories = new Repositories();
    private final Injection injection = new Injection();
    private final Set<Element> transactional = new HashSet<>();

    @Override
    public void contribute(JavaContext scope) {
        Set<Element> controllers = new HashSet<>();
        for (var s : scope.symbols()) {
            if (!(s.element() instanceof TypeElement type)) continue;
            var ann = annotations(scope, s);
            if (ann.containsKey(WEB + "RestController")
                    || ann.containsKey(STEREOTYPE + "Controller")) controllers.add(type);
            repositories.inspect(scope, s);
            injection.registerBean(scope, s, ann);
            transaction(scope, s, ann.get(TRANSACTIONAL));
        }
        for (var s : scope.symbols()) {
            if (!(s.element() instanceof ExecutableElement method)) continue;
            var owner = scope.symbol(method.getEnclosingElement());
            if (owner == null) continue;
            var ann = annotations(scope, s);
            if (ann.containsKey(CONTEXT + "Bean")) injection.registerBean(scope, s, ann);
            if (scope.own(s) && controllers.contains(owner.element()))
                Routes.discover(scope, owner, s, ann);
            var tx = ann.get(TRANSACTIONAL);
            if (tx != null) transaction(scope, s, tx);
            else if (transactional.contains(owner.element())) {
                transactional.add(method);
                var a = annotations(scope, owner).get(TRANSACTIONAL);
                scope.annotate(
                        s,
                        Map.of(
                                "transactional",
                                "type: " + transactionOptions(a),
                                "transactionalLine",
                                Integer.toString(scope.line(owner, a))));
            }
        }
        injection.discover(scope);
    }

    private void transaction(JavaContext scope, Symbol s, AnnotationTree tx) {
        if (tx == null) return;
        transactional.add(s.element());
        scope.annotate(
                s,
                Map.of(
                        "transactional",
                        transactionOptions(tx),
                        "transactionalLine",
                        Integer.toString(scope.line(s, tx))));
    }

    private static String transactionOptions(AnnotationTree a) {
        var attrs = new TreeMap<String, String>();
        arguments(a)
                .forEach(
                        (key, v) -> {
                            String safe = v.toString();
                            if (safe.matches("[a-zA-Z0-9_., {}-]+")) attrs.put(key, safe);
                            else attrs.put(key, "<explicit>");
                        });
        return attrs.isEmpty() ? "@Transactional" : "@Transactional" + attrs;
    }

    @Override
    public boolean onCall(JavaContext scope, Call call) {
        if (call.self() && transactional.contains(call.target()))
            scope.problem(
                    call.caller(),
                    call.tree(),
                    "TRANSACTION_SELF_CALL",
                    "Direct self-invocation of @Transactional method");
        if (repositories.onCall(scope, call)) return true;
        injection.onCall(scope, call);
        return false;
    }

    static Map<String, AnnotationTree> annotations(JavaContext scope, Symbol owner) {
        return annotations(
                scope,
                owner,
                switch (owner.path().getLeaf()) {
                    case MethodTree m -> m.getModifiers();
                    case ClassTree c -> c.getModifiers();
                    case VariableTree v -> v.getModifiers();
                    default ->
                            throw new IllegalArgumentException("Expected an annotated declaration");
                });
    }

    static Map<String, AnnotationTree> annotations(
            JavaContext scope, Symbol owner, ModifiersTree modifiers) {
        Map<String, AnnotationTree> result = new LinkedHashMap<>();
        for (var a : modifiers.getAnnotations()) result.put(scope.annotationName(owner, a), a);
        return result;
    }

    static Map<String, ExpressionTree> arguments(AnnotationTree annotation) {
        Map<String, ExpressionTree> result = new LinkedHashMap<>();
        if (annotation == null) return result;
        for (ExpressionTree arg : annotation.getArguments()) {
            if (arg instanceof AssignmentTree pair)
                result.put(pair.getVariable().toString(), pair.getExpression());
            else result.put("value", arg);
        }
        return result;
    }

    static List<? extends ExpressionTree> values(ExpressionTree value) {
        if (value == null) return List.of();
        if (value instanceof NewArrayTree array && array.getInitializers() != null)
            return array.getInitializers();
        return List.of(value);
    }

    static String literal(ExpressionTree tree) {
        if (tree instanceof LiteralTree literal
                && literal.getValue() instanceof String s
                && !s.contains("${")
                && !s.contains("#{")) return s;
        return null;
    }
}
