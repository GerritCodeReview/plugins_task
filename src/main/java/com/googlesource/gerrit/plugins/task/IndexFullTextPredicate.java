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

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Lists;
import com.google.common.primitives.Ints;
import com.google.gerrit.entities.Change;
import com.google.gerrit.exceptions.StorageException;
import com.google.gerrit.index.FieldType;
import com.google.gerrit.index.IndexConfig;
import com.google.gerrit.index.QueryOptions;
import com.google.gerrit.index.query.AndPredicate;
import com.google.gerrit.index.query.FieldBundle;
import com.google.gerrit.index.query.Matchable;
import com.google.gerrit.index.query.NotPredicate;
import com.google.gerrit.index.query.OrPredicate;
import com.google.gerrit.index.query.Predicate;
import com.google.gerrit.index.query.QueryParseException;
import com.google.gerrit.server.index.change.ChangeField;
import com.google.gerrit.server.index.change.ChangeIndex;
import com.google.gerrit.server.query.change.ChangeData;
import com.google.gerrit.server.query.change.ChangeIndexPredicate;
import com.google.gerrit.server.query.change.ChangePredicates;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Evaluates full-text predicates through the change index in request-local batches.
 *
 * <p>Full-text children of the same AND or OR share one index read per batch, so a long OR of
 * full-text terms costs one round trip instead of one per term.
 */
public class IndexFullTextPredicate extends Predicate<ChangeData> implements Matchable<ChangeData> {
  public static class Cache {
    private final Supplier<ChangeIndex> index;
    private final IndexConfig config;
    private final int batchSize;
    private final Map<Change.Id, Batch> batches = new HashMap<>();
    private final Map<Predicate<ChangeData>, IndexFullTextPredicate> predicates = new HashMap<>();

    public Cache(Supplier<ChangeIndex> index, IndexConfig config) {
      this.index = index;
      this.config = config;
      batchSize =
          Math.max(
              1, Ints.min(100, config.maxLimit(), config.maxPageSize(), config.maxTerms() - 1));
    }

    public void addChanges(Collection<ChangeData> changes) {
      List<Change.Id> added =
          changes.stream()
              .map(ChangeData::virtualId)
              .filter(id -> !batches.containsKey(id))
              .distinct()
              .toList();
      // Existing batches stay immutable so cached negative matches remain valid.
      for (List<Change.Id> ids : Lists.partition(added, batchSize)) {
        Batch batch = new Batch(ids);
        ids.forEach(id -> batches.put(id, batch));
      }
    }

    public Predicate<ChangeData> rewrite(Predicate<ChangeData> predicate)
        throws QueryParseException {
      if (isFullTextLeaf(predicate)
          || (isFullText(predicate) && predicate.getLeafCount() > 1 && fitsOneRead(predicate))) {
        return indexed(predicate);
      }
      if (!isBoolean(predicate)) {
        return predicate;
      }
      boolean combine = !(predicate instanceof NotPredicate);
      List<Predicate<ChangeData>> children = new ArrayList<>(predicate.getChildCount());
      List<Predicate<ChangeData>> fullText = new ArrayList<>();
      int fullTextAt = -1;
      boolean changed = false;
      for (Predicate<ChangeData> child : predicate.getChildren()) {
        if (combine && isFullText(child)) {
          if (fullText.isEmpty()) {
            fullTextAt = children.size();
            children.add(child);
          }
          fullText.add(child);
          continue;
        }
        Predicate<ChangeData> rewritten = rewrite(child);
        children.add(rewritten);
        changed |= rewritten != child;
      }
      if (!fullText.isEmpty()) {
        Predicate<ChangeData> group =
            fullText.size() == 1 ? fullText.get(0) : predicate.copy(fullText);
        if (group == fullText.get(0) || fitsOneRead(group)) {
          children.set(fullTextAt, rewrite(group));
        } else {
          children.remove(fullTextAt);
          for (Predicate<ChangeData> child : fullText) {
            children.add(fullTextAt++, rewrite(child));
          }
        }
        changed = true;
      }
      return changed ? predicate.copy(children) : predicate;
    }

    private IndexFullTextPredicate indexed(Predicate<ChangeData> predicate)
        throws QueryParseException {
      IndexFullTextPredicate rewritten = predicates.get(predicate);
      if (rewritten == null) {
        rewritten = new IndexFullTextPredicate(predicate, index.get(), this);
        predicates.put(predicate, rewritten);
      }
      return rewritten;
    }

    /** The batch ids and the full-text terms must stay within the index term limit together. */
    private boolean fitsOneRead(Predicate<ChangeData> predicate) {
      return predicate.getLeafCount() + batchSize <= config.maxTerms();
    }

    private Batch getBatch(ChangeData change) {
      Batch batch = batches.get(change.virtualId());
      if (batch == null) {
        addChanges(ImmutableList.of(change));
        batch = batches.get(change.virtualId());
      }
      return batch;
    }
  }

  private static boolean isBoolean(Predicate<ChangeData> predicate) {
    return predicate instanceof AndPredicate
        || predicate instanceof OrPredicate
        || predicate instanceof NotPredicate;
  }

  /** Preserve subclasses that implement their own matching behavior. */
  private static boolean isFullTextLeaf(Predicate<ChangeData> predicate) {
    return predicate.getClass() == ChangeIndexPredicate.class
        && ((ChangeIndexPredicate) predicate).getType() == FieldType.FULL_TEXT;
  }

  private static boolean isFullText(Predicate<ChangeData> predicate) {
    if (isBoolean(predicate)) {
      return predicate.getChildren().stream().allMatch(IndexFullTextPredicate::isFullText);
    }
    return isFullTextLeaf(predicate);
  }

  private static class Batch {
    final Predicate<ChangeData> changes;
    final int size;

    Batch(List<Change.Id> ids) {
      changes = Predicate.or(ids.stream().map(ChangePredicates::idStr).toList());
      size = ids.size();
    }
  }

  private final Predicate<ChangeData> original;
  private final ChangeIndex index;
  private final Cache cache;
  private final Map<Batch, Set<Change.Id>> matches = new HashMap<>();

  private IndexFullTextPredicate(Predicate<ChangeData> original, ChangeIndex index, Cache cache)
      throws QueryParseException {
    if (index == null) {
      throw new QueryParseException("Full-text task queries require a search index");
    }
    this.original = original;
    this.index = index;
    this.cache = cache;
    // Validate during parsing so short-circuit evaluation cannot hide invalid queries.
    index.getSource(original, QueryOptions.create(cache.config, 0, 1, ImmutableSet.of()));
  }

  @Override
  public boolean match(ChangeData changeData) {
    Batch batch = cache.getBatch(changeData);
    Set<Change.Id> matched = matches.get(batch);
    if (matched == null) {
      matched = read(batch);
      matches.put(batch, matched);
    }
    return matched.contains(changeData.virtualId());
  }

  @Override
  public int getCost() {
    return 1;
  }

  @Override
  public Predicate<ChangeData> copy(Collection<? extends Predicate<ChangeData>> children) {
    if (!children.isEmpty()) {
      throw new IllegalArgumentException("Expected 0 children");
    }
    return this;
  }

  @Override
  public int hashCode() {
    return original.hashCode();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof IndexFullTextPredicate p && original.equals(p.original);
  }

  @Override
  public String toString() {
    return original.toString();
  }

  private Set<Change.Id> read(Batch batch) {
    QueryOptions options =
        QueryOptions.create(
            cache.config,
            0,
            batch.size,
            ImmutableSet.of(ChangeField.NUMERIC_ID_STR_SPEC.getName()));
    try {
      Set<Change.Id> matched = new HashSet<>();
      for (FieldBundle fields :
          index.getSource(Predicate.and(batch.changes, original), options).readRaw().toList()) {
        matched.add(Change.id(Integer.parseInt(fields.getValue(ChangeField.NUMERIC_ID_STR_SPEC))));
      }
      return matched;
    } catch (QueryParseException e) {
      throw new StorageException(e);
    }
  }
}
