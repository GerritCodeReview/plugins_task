// Copyright (C) 2026 The Android Open Source Project
//
// Licensed under the Apache License, Version 2.0 (the "License").
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.googlesource.gerrit.plugins.task;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.gerrit.entities.Change;
import com.google.gerrit.entities.Project;
import com.google.gerrit.exceptions.StorageException;
import com.google.gerrit.index.IndexConfig;
import com.google.gerrit.index.query.AndPredicate;
import com.google.gerrit.index.query.DataSource;
import com.google.gerrit.index.query.FieldBundle;
import com.google.gerrit.index.query.IndexPredicate;
import com.google.gerrit.index.query.ListResultSet;
import com.google.gerrit.index.query.NotPredicate;
import com.google.gerrit.index.query.OrPredicate;
import com.google.gerrit.index.query.Predicate;
import com.google.gerrit.index.query.QueryParseException;
import com.google.gerrit.index.query.ResultSet;
import com.google.gerrit.server.index.change.ChangeField;
import com.google.gerrit.server.index.change.ChangeIndex;
import com.google.gerrit.server.query.change.ChangeData;
import com.google.gerrit.server.query.change.ChangePredicates;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import junit.framework.TestCase;
import org.eclipse.jgit.lib.ObjectId;

/** Covers batching and caching. Matching semantics are covered by PredicateCacheTest. */
public class IndexFullTextPredicateTest extends TestCase {
  private final ChangeIndex index = mock(ChangeIndex.class);
  private final Map<Integer, String> messages = new HashMap<>();
  private IndexFullTextPredicate.Cache cache = newCache(IndexConfig.createDefault());
  private int reads;
  private boolean failNextRead;

  @Override
  protected void setUp() throws Exception {
    when(index.getSource(any(), any()))
        .thenAnswer(
            invocation -> {
              Predicate<ChangeData> query = invocation.getArgument(0);
              @SuppressWarnings("unchecked")
              DataSource<ChangeData> source = mock(DataSource.class);
              when(source.readRaw()).thenAnswer(unused -> read(query));
              return source;
            });
  }

  public void testSharesMatchesAndNonMatchesAcrossQueries() throws Exception {
    messages.put(1, "wifi bluetooth");
    messages.put(2, "bluetooth");
    cache.addChanges(ImmutableList.of(changeData(1), changeData(2)));
    Predicate<ChangeData> positive = rewrite(ChangePredicates.message("wifi"));
    Predicate<ChangeData> negative = rewrite(Predicate.not(ChangePredicates.message("wifi")));

    assertTrue(positive.asMatchable().match(changeData(1)));
    assertFalse(positive.asMatchable().match(changeData(2)));
    assertFalse(negative.asMatchable().match(changeData(1)));
    assertTrue(negative.asMatchable().match(changeData(2)));
    assertEquals(1, reads);
  }

  public void testCombinesFullTextChildrenIntoOneRead() throws Exception {
    messages.put(1, "wifi");
    messages.put(2, "bluetooth");
    messages.put(3, "modem");
    List<ChangeData> changes = ImmutableList.of(changeData(1), changeData(2), changeData(3));
    cache.addChanges(changes);
    Predicate<ChangeData> or =
        rewrite(
            Predicate.or(
                ChangePredicates.message("wifi"),
                ChangePredicates.message("bluetooth"),
                ChangePredicates.message("zzz")));
    assertMatches(or, changes, true, true, false);
    assertEquals(1, reads);

    Predicate<ChangeData> cheap = Predicate.any();
    Predicate<ChangeData> and =
        rewrite(
            Predicate.and(
                cheap,
                ChangePredicates.message("wifi"),
                cheap,
                Predicate.not(ChangePredicates.message("bluetooth"))));
    assertEquals(3, and.getChildCount());
    assertEquals(
        1, and.getChildren().stream().filter(c -> c instanceof IndexFullTextPredicate).count());
    assertMatches(and, changes, true, false, false);
    assertEquals(2, reads);
  }

  public void testSplitsFullTextChildrenThatExceedMaxTerms() throws Exception {
    cache = newCache(IndexConfig.builder().maxTerms(3).build());
    messages.put(1, "wifi");
    messages.put(2, "bluetooth");
    List<ChangeData> changes = ImmutableList.of(changeData(1), changeData(2), changeData(3));
    cache.addChanges(changes);
    Predicate<ChangeData> or =
        rewrite(
            Predicate.or(ChangePredicates.message("wifi"), ChangePredicates.message("bluetooth")));
    assertEquals(2, or.getChildCount());
    assertMatches(or, changes, true, true, false);
    // Each leaf is read once per batch because batches hold at most two changes
    assertEquals(4, reads);
  }

  public void testBatchesLateChangesWithoutInvalidatingEarlierResults() throws Exception {
    messages.put(1, "wifi");
    messages.put(3, "wifi");
    cache.addChanges(ImmutableList.of(changeData(1), changeData(2)));
    Predicate<ChangeData> predicate = rewrite(ChangePredicates.message("wifi"));
    assertTrue(predicate.asMatchable().match(changeData(1)));
    assertFalse(predicate.asMatchable().match(changeData(2)));

    cache.addChanges(ImmutableList.of(changeData(2), changeData(3), changeData(4)));
    assertTrue(predicate.asMatchable().match(changeData(3)));
    assertFalse(predicate.asMatchable().match(changeData(4)));
    assertFalse(predicate.asMatchable().match(changeData(2)));
    assertTrue(predicate.asMatchable().match(changeData(1)));
    assertEquals(2, reads);
  }

  public void testCachesChangesWithoutARegisteredBatch() throws Exception {
    messages.put(1, "wifi");
    Predicate<ChangeData> predicate = rewrite(ChangePredicates.message("wifi"));
    for (int i = 0; i < 3; i++) {
      assertTrue(predicate.asMatchable().match(changeData(1)));
      assertFalse(predicate.asMatchable().match(changeData(2)));
    }
    assertEquals(2, reads);
  }

  public void testBoundsBatchSize() throws Exception {
    assertBatchedReads(IndexConfig.createDefault(), 205, 3);
    assertBatchedReads(IndexConfig.builder().maxPageSize(2).build(), 5, 3);
  }

  public void testFailedReadsDoNotCacheNonMatches() throws Exception {
    messages.put(1, "wifi");
    cache.addChanges(ImmutableList.of(changeData(1), changeData(2)));
    Predicate<ChangeData> predicate = rewrite(ChangePredicates.message("wifi"));
    failNextRead = true;
    try {
      predicate.asMatchable().match(changeData(1));
      fail("Expected the index read to fail");
    } catch (StorageException expected) {
      assertEquals("Index read failed", expected.getMessage());
    }
    assertTrue(predicate.asMatchable().match(changeData(1)));
    assertFalse(predicate.asMatchable().match(changeData(2)));
    assertEquals(2, reads);
  }

  public void testUsesTheIndexedVirtualId() throws Exception {
    messages.put(101, "wifi");
    ChangeData change =
        ChangeData.createForTest(
            Project.nameKey("project"),
            Change.id(1),
            1,
            ObjectId.zeroId(),
            (serverId, id) -> Change.id(101),
            null);
    cache.addChanges(ImmutableList.of(change, changeData(1)));
    Predicate<ChangeData> predicate = rewrite(ChangePredicates.message("wifi"));
    assertTrue(predicate.asMatchable().match(change));
    assertFalse(predicate.asMatchable().match(changeData(1)));
    assertEquals(1, reads);
  }

  public void testRequiresAnIndexOnlyForFullText() throws Exception {
    IndexFullTextPredicate.Cache withoutIndex =
        new IndexFullTextPredicate.Cache(() -> null, IndexConfig.createDefault());
    Predicate<ChangeData> other = ChangePredicates.prefixSubject("fix");
    assertSame(other, withoutIndex.rewrite(other));
    try {
      withoutIndex.rewrite(ChangePredicates.message("fix"));
      fail("Expected an unavailable search index to invalidate the query");
    } catch (QueryParseException expected) {
      assertTrue(expected.getMessage().contains("require a search index"));
    }
  }

  private void assertBatchedReads(IndexConfig limits, int count, int expectedReads)
      throws Exception {
    reads = 0;
    cache = newCache(limits);
    List<ChangeData> changes =
        IntStream.rangeClosed(1, count).mapToObj(IndexFullTextPredicateTest::changeData).toList();
    changes.forEach(change -> messages.put(change.getId().get(), "wifi"));
    cache.addChanges(changes);
    Predicate<ChangeData> predicate = rewrite(ChangePredicates.message("wifi"));
    for (ChangeData change : changes) {
      assertTrue(predicate.asMatchable().match(change));
    }
    assertEquals(expectedReads, reads);
  }

  private static void assertMatches(
      Predicate<ChangeData> predicate, List<ChangeData> changes, boolean... expected) {
    for (int i = 0; i < changes.size(); i++) {
      assertEquals(
          predicate + " on " + changes.get(i).getId(),
          expected[i],
          predicate.asMatchable().match(changes.get(i)));
    }
  }

  /** Answers the batch query over the indexed messages. */
  private ResultSet<FieldBundle> read(Predicate<ChangeData> query) {
    reads++;
    if (failNextRead) {
      failNextRead = false;
      throw new StorageException("Index read failed");
    }
    List<String> ids = new ArrayList<>();
    collectIds(query, ids);
    ImmutableList.Builder<FieldBundle> results = ImmutableList.builder();
    for (String number : ids) {
      if (matches(query, number)) {
        results.add(
            new FieldBundle(
                ImmutableListMultimap.of(ChangeField.NUMERIC_ID_STR_SPEC.getName(), number),
                false));
      }
    }
    return new ListResultSet<>(results.build());
  }

  private static boolean isId(Predicate<ChangeData> predicate) {
    return predicate instanceof IndexPredicate<ChangeData> p
        && p.getField().getName().equals(ChangeField.NUMERIC_ID_STR_SPEC.getName());
  }

  private static void collectIds(Predicate<ChangeData> predicate, List<String> ids) {
    if (isId(predicate)) {
      ids.add(((IndexPredicate<ChangeData>) predicate).getValue());
    }
    predicate.getChildren().forEach(child -> collectIds(child, ids));
  }

  private boolean matches(Predicate<ChangeData> predicate, String number) {
    if (predicate instanceof AndPredicate) {
      return predicate.getChildren().stream().allMatch(child -> matches(child, number));
    }
    if (predicate instanceof OrPredicate) {
      return predicate.getChildren().stream().anyMatch(child -> matches(child, number));
    }
    if (predicate instanceof NotPredicate) {
      return !matches(predicate.getChild(0), number);
    }
    IndexPredicate<ChangeData> leaf = (IndexPredicate<ChangeData>) predicate;
    if (isId(leaf)) {
      return leaf.getValue().equals(number);
    }
    assertEquals(ChangeField.COMMIT_MESSAGE.getName(), leaf.getField().getName());
    String message = messages.getOrDefault(Integer.parseInt(number), "");
    return Arrays.asList(message.split(" ")).contains(leaf.getValue());
  }

  private IndexFullTextPredicate.Cache newCache(IndexConfig limits) {
    return new IndexFullTextPredicate.Cache(() -> index, limits);
  }

  private Predicate<ChangeData> rewrite(Predicate<ChangeData> predicate)
      throws QueryParseException {
    return cache.rewrite(predicate);
  }

  private static ChangeData changeData(int number) {
    return ChangeData.createForTest(
        Project.nameKey("project"),
        Change.id(number),
        1,
        ObjectId.zeroId(),
        (serverId, id) -> id,
        null);
  }
}
