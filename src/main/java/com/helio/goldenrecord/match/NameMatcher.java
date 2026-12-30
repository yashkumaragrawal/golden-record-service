package com.helio.goldenrecord.match;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.stereotype.Component;

/** Decides whether two first names can belong to the same person. */
@Component
public class NameMatcher {
    public enum Result { COMPATIBLE, DOUBTFUL, DIFFERENT }

    private final Map<String, Set<String>> formalNames = new HashMap<>();

    public NameMatcher() throws IOException {
        try (var in = new BufferedReader(new InputStreamReader(
                NameMatcher.class.getResourceAsStream("/nicknames.csv"), StandardCharsets.UTF_8))) {
            in.lines().filter(l -> !l.isBlank() && !l.startsWith("#")).forEach(l -> {
                String[] p = l.split(",");
                formalNames.computeIfAbsent(p[0].trim(), k -> new TreeSet<>()).add(p[1].trim());
            });
        }
    }

    public boolean isNickname(String name) {
        return formalNames.containsKey(Normalizer.key(name));
    }

    public Result compare(String first, String second) {
        String a = Normalizer.key(first);
        String b = Normalizer.key(second);
        if (a.isEmpty() || b.isEmpty()) return Result.DOUBTFUL;
        if (a.equals(b)) return a.length() == 1 ? Result.DOUBTFUL : Result.COMPATIBLE;

        Set<String> fa = formalNames.getOrDefault(a, Set.of(a));
        Set<String> fb = formalNames.getOrDefault(b, Set.of(b));
        if (fa.stream().anyMatch(fb::contains)) {
            return fa.size() == 1 && fb.size() == 1 ? Result.COMPATIBLE : Result.DOUBTFUL;
        }
        boolean initial = (a.length() == 1 || b.length() == 1) && a.charAt(0) == b.charAt(0);
        // A likely typo is never auto-merged: twins often have near-identical names.
        int allowed = Math.min(a.length(), b.length()) >= 6 ? 2 : 1;
        return initial || editDistance(a, b) <= allowed ? Result.DOUBTFUL : Result.DIFFERENT;
    }

    private static int editDistance(String a, String b) {
        int[] prev = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int[] cur = new int[b.length() + 1];
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int swap = prev[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
                cur[j] = Math.min(swap, Math.min(prev[j], cur[j - 1]) + 1);
            }
            prev = cur;
        }
        return prev[b.length()];
    }
}
