package dev.cortex.spring;

import com.sun.source.tree.*;

import dev.cortex.java.JavaContext;
import dev.cortex.java.JavaContext.*;
import dev.cortex.model.Node;

import java.util.*;

import javax.lang.model.element.*;
import javax.lang.model.type.*;

/** A repository-specific use links to its generic declaration in one direction only. */
final class Repositories {
    private static final Set<String> BASES =
            Set.of(
                    "org.springframework.data.jpa.repository.JpaRepository",
                    "org.springframework.data.repository.CrudRepository",
                    "org.springframework.data.repository.reactive.ReactiveCrudRepository");
    private final Map<Element, Symbol> repositories = new HashMap<>();

    void inspect(JavaContext ctx, Symbol s) {
        if (!(s.element() instanceof TypeElement type) || !type.getKind().isInterface()) return;
        var unit = s.path().getCompilationUnit();
        for (var base : ((ClassTree) s.path().getLeaf()).getImplementsClause()) {
            if (!(base instanceof ParameterizedTypeTree p) || p.getTypeArguments().size() != 2)
                continue;
            var mirror =
                    ctx.trees().getTypeMirror(new com.sun.source.util.TreePath(s.path(), base));
            String name =
                    JavaContext.incomplete(mirror)
                            ? JavaContext.imported(unit, p.getType().toString())
                            : ctx.types().erasure(mirror).toString();
            if (!BASES.contains(name)) continue;
            repositories.put(type, s);
            ctx.annotate(
                    s,
                    Map.of(
                            "repository",
                            name,
                            "entity",
                            p.getTypeArguments().getFirst().toString(),
                            "idType",
                            p.getTypeArguments().getLast().toString()));
        }
    }

    boolean onCall(JavaContext ctx, Call call) {
        if (!(call.receiver() instanceof DeclaredType receiver)
                || receiver.getKind() == TypeKind.ERROR) return false;
        var repo = repositories.get(receiver.asElement());
        if (repo == null
                || call.target() != null
                        && call.target().getEnclosingElement().equals(repo.element())) return false;
        if (call.target() != null && !call.target().getEnclosingElement().getKind().isInterface())
            return false;
        boolean known = call.complete();
        var caller = call.caller();
        String key = repo.node().id() + "#" + call.method();
        String name = repo.node().name() + "." + call.method();
        var attrs = new TreeMap<String, String>();
        attrs.put("receiver", repo.node().id());
        String declaration = null;
        if (known) {
            var target = call.target();
            var sig = (ExecutableType) ctx.types().asMemberOf(receiver, target);
            key += ctx.signature(sig.getParameterTypes(), false);
            name += ctx.signature(sig.getParameterTypes(), true);
            var origin = ctx.symbol(target);
            if (origin != null) declaration = origin.node().id();
            else {
                var owner = (TypeElement) target.getEnclosingElement();
                var parameters =
                        target.getParameters().stream().map(p -> p.asType().toString()).toList();
                String signature = call.method() + "(" + String.join(",", parameters) + ")";
                declaration = "external:" + owner.getQualifiedName() + "#" + signature;
                ctx.add(
                        new Node(
                                declaration,
                                "METHOD",
                                owner.getSimpleName() + "." + signature,
                                repo.source().module(),
                                repo.source().path(),
                                repo.node().line(),
                                Map.of(
                                        "external",
                                        "true",
                                        "owner",
                                        owner.getQualifiedName().toString())));
            }
            attrs.put("declaration", declaration);
        } else {
            var pos =
                    ctx.trees()
                            .getSourcePositions()
                            .getStartPosition(caller.path().getCompilationUnit(), call.tree());
            key += "/" + call.arity() + "@" + caller.source().path() + ":" + pos;
            name += "(" + String.join(",", Collections.nCopies(call.arity(), "?")) + ")";
            attrs.put("partialSignature", "true");
        }
        ctx.add(
                new Node(
                        key,
                        "METHOD",
                        name,
                        repo.source().module(),
                        caller.source().path(),
                        ctx.line(caller, call.tree()),
                        attrs));
        ctx.link(
                caller.node().id(),
                key,
                call.relation(),
                known ? "RESOLVED" : "CANDIDATE",
                caller,
                call.tree(),
                call.detail()
                        + " receiver="
                        + repo.node().id()
                        + (known ? "" : " inherited signature unavailable"));
        if (declaration != null)
            ctx.link(
                    key,
                    declaration,
                    "REFERENCES",
                    "RESOLVED",
                    caller,
                    call.tree(),
                    "Inherited method declaration");
        return true;
    }
}
