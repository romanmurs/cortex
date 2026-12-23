package dev.cortex.spring;

import static dev.cortex.spring.SpringFacts.*;

import com.sun.source.tree.*;

import dev.cortex.java.JavaContext;
import dev.cortex.java.JavaContext.Symbol;
import dev.cortex.model.Node;

import java.util.*;

final class Routes {
    private static final Map<String, String> VERBS =
            Map.of(
                    WEB + "GetMapping",
                    "GET",
                    WEB + "PostMapping",
                    "POST",
                    WEB + "PutMapping",
                    "PUT",
                    WEB + "PatchMapping",
                    "PATCH",
                    WEB + "DeleteMapping",
                    "DELETE",
                    WEB + "RequestMapping",
                    "*");
    private static final Set<String> ALLOWED =
            Set.of("GET", "POST", "PUT", "PATCH", "HEAD", "DELETE", "OPTIONS", "TRACE");

    private record Mapping(List<String> paths, Set<String> verbs, String restrictions) {}

    static void discover(
            JavaContext ctx,
            Symbol owner,
            Symbol handler,
            Map<String, AnnotationTree> annotations) {
        for (var entry : annotations.entrySet()) {
            if (!VERBS.containsKey(entry.getKey())) continue;
            AnnotationTree route = entry.getValue();
            AnnotationTree prefix = annotations(ctx, owner).get(WEB + "RequestMapping");
            Mapping parent = parse(ctx, owner, prefix, "*");
            Mapping child = parse(ctx, handler, route, VERBS.get(entry.getKey()));
            if (parent == null || child == null) {
                ctx.link(
                        handler.node().id(),
                        "",
                        "REFERENCES",
                        "UNRESOLVED",
                        handler,
                        route,
                        "Dynamic HTTP mapping");
                continue;
            }
            Set<String> verbs = new TreeSet<>(parent.verbs);
            verbs.addAll(child.verbs);
            if (verbs.isEmpty()) verbs.add("*");
            for (String base : parent.paths)
                for (String tail : child.paths)
                    for (String verb : verbs) {
                        String path =
                                base.isEmpty()
                                        ? tail
                                        : tail.isEmpty()
                                                ? base
                                                : base.replaceFirst("/+$", "")
                                                        + "/"
                                                        + tail.replaceFirst("^/+", "");
                        if (!path.startsWith("/")) path = "/" + path;
                        String name = verb + " " + path;
                        String conditions = (parent.restrictions + " " + child.restrictions).trim();
                        String key = handler.node().id() + "@" + name;
                        if (!conditions.isEmpty()) key += "|" + conditions;
                        ctx.add(
                                new Node(
                                        key,
                                        "ENDPOINT",
                                        name,
                                        handler.source().module(),
                                        handler.source().path(),
                                        ctx.line(handler, route),
                                        Map.of(
                                                "conditions",
                                                conditions,
                                                "handler",
                                                handler.node().id())));
                        ctx.link(
                                key,
                                handler.node().id(),
                                "ROUTES_TO",
                                "DECLARED",
                                handler,
                                route,
                                "Spring HTTP mapping");
                    }
        }
    }

    private static Mapping parse(
            JavaContext ctx, Symbol s, AnnotationTree annotation, String verb) {
        if (annotation == null) return new Mapping(List.of(""), Set.of(), "");
        var args = arguments(annotation);
        List<String> paths = new ArrayList<>();
        for (var path : values(args.getOrDefault("path", args.get("value")))) {
            String value = literal(path);
            if (value == null) return dynamic(ctx, s, annotation);
            paths.add(value);
        }
        if (paths.isEmpty()) paths.add("");
        Set<String> verbs = new TreeSet<>();
        if (!verb.equals("*")) verbs.add(verb);
        for (var method : values(args.get("method"))) {
            var name = JavaContext.simple(method.toString());
            if (!ALLOWED.contains(name)) return dynamic(ctx, s, annotation);
            verbs.add(name);
        }
        List<String> restrictions = new ArrayList<>();
        for (String field : List.of("params", "headers", "produces", "consumes")) {
            for (var expression : values(args.get(field))) {
                var value = literal(expression);
                if (value == null) return dynamic(ctx, s, annotation);
                if (field.equals("params") || field.equals("headers"))
                    value = value.replaceFirst("=.*", "=<value>");
                restrictions.add(field + ":" + value);
            }
        }
        return new Mapping(paths, verbs, String.join(" ", restrictions));
    }

    private static Mapping dynamic(JavaContext ctx, Symbol s, AnnotationTree a) {
        ctx.problem(
                s,
                a,
                "DYNAMIC_MAPPING",
                "HTTP mapping contains an unsupported expression or placeholder");
        return null;
    }
}
