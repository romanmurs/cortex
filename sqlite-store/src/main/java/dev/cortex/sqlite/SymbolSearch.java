package dev.cortex.sqlite;

import dev.cortex.model.Node;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Shared normalization for indexing and querying, including HTTP routes stored as names. */
final class SymbolSearch {
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Pattern CAMEL =
            Pattern.compile("(?<=[\\p{Ll}\\p{N}])(?=\\p{Lu})|(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})");
    private static final int MAX_QUERY_TERMS = 64;

    private SymbolSearch() {}

    static Object[] document(Node node) {
        String id = node.id();
        int at = id.indexOf('@'); // Provisional symbol IDs carry a source position after '@'.
        String stable = at < 0 ? id : id.substring(0, at);
        return new Object[] {
            id, indexed(node.name()), indexed(node.path()), indexed(node.module() + " " + stable)
        };
    }

    static List<String> search(Connection db, String query, int limit) throws SQLException {
        if (limit <= 0) return List.of();
        // MATCH has its own grammar. Bind only individually quoted alphanumeric tokens.
        String terms =
                tokens(query, MAX_QUERY_TERMS).stream()
                        .map(token -> "\"" + token + "\"")
                        .collect(Collectors.joining(" OR "));
        if (terms.isEmpty()) return List.of();
        try (var statement =
                db.prepareStatement(
                        """
                        SELECT id FROM symbols WHERE symbols MATCH ?
                        ORDER BY bm25(symbols, 0.0, 8.0, 2.0, 1.0), id LIMIT ?
                        """)) {
            statement.setString(1, terms);
            statement.setInt(2, limit);
            var ids = new ArrayList<String>();
            try (var hits = statement.executeQuery()) {
                while (hits.next()) ids.add(hits.getString(1));
            }
            return ids;
        }
    }

    private static String indexed(String source) {
        return String.join(" ", tokens(source, Integer.MAX_VALUE));
    }

    private static LinkedHashSet<String> tokens(String source, int limit) {
        var tokens = new LinkedHashSet<String>();
        var words = WORD.matcher(source);
        while (tokens.size() < limit && words.find()) {
            String word = words.group();
            tokens.add(word.toLowerCase(Locale.ROOT));
            for (String part : CAMEL.split(word)) {
                if (tokens.size() == limit) break;
                tokens.add(part.toLowerCase(Locale.ROOT));
            }
        }
        return tokens;
    }
}
