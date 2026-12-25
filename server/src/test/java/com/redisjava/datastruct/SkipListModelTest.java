package com.redisjava.datastruct;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Random operations on SkipList checked against a plain sorted list. */
public class SkipListModelTest {

    private record E(String member, double score) {
    }

    private static final Comparator<E> ORDER = Comparator.comparingDouble(E::score)
            .thenComparing(e -> e.member.getBytes(StandardCharsets.UTF_8), Arrays::compare);

    @Test
    public void testRandomOperations_matchSortedModel() {
        Random rnd = new Random(42);
        SkipList zset = new SkipList();
        Map<String, Double> model = new HashMap<>();

        for (int step = 0; step < 20_000; step++) {
            String member = "m" + rnd.nextInt(500);
            byte[] mb = member.getBytes(StandardCharsets.UTF_8);
            int op = rnd.nextInt(10);
            if (op < 6) {
                double score = rnd.nextInt(50);
                assertEquals(model.containsKey(member) ? 0 : 1, zset.zadd(score, mb));
                model.put(member, score);
            } else if (op < 8) {
                assertEquals(model.remove(member) != null, zset.zrem(mb));
            } else if (op < 9) {
                double min = rnd.nextInt(50);
                double max = min + rnd.nextInt(10);
                long removed = model.values().stream().filter(s -> s >= min && s <= max).count();
                model.values().removeIf(s -> s >= min && s <= max);
                assertEquals(removed, zset.zremrangeByScore(min, max));
            }

            if (step % 100 == 0 || op == 9) {
                List<E> sorted = new ArrayList<>();
                model.forEach((m, s) -> sorted.add(new E(m, s)));
                sorted.sort(ORDER);
                assertEquals(sorted.size(), zset.zcard());
                SkipList.ZEntry[] all = zset.zrange(0, -1);
                for (int i = 0; i < sorted.size(); i++) {
                    assertEquals(sorted.get(i).member, new String(all[i].member, StandardCharsets.UTF_8));
                    assertEquals(i, zset.zrank(all[i].member));
                    assertEquals(sorted.get(i).score, zset.zscore(all[i].member));
                }
                if (!sorted.isEmpty()) {
                    int a = rnd.nextInt(sorted.size());
                    int b = a + rnd.nextInt(sorted.size() - a);
                    SkipList.ZEntry[] slice = zset.zrange(a, b);
                    assertEquals(b - a + 1, slice.length);
                    assertEquals(sorted.get(a).member, new String(slice[0].member, StandardCharsets.UTF_8));
                    double min = rnd.nextInt(50);
                    double max = min + rnd.nextInt(20);
                    long count = sorted.stream().filter(e -> e.score >= min && e.score <= max).count();
                    assertEquals(count, zset.zcount(min, max));
                    assertEquals(count, zset.zrangeByScore(min, max, 0, -1).length);
                }
            }
        }
    }
}
