// Copyright (C) 2024 The Android Open Source Project
//
// Licensed under the Apache License, Version 2.0 (the "License");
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

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static com.google.gerrit.testing.GerritJUnit.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.gerrit.acceptance.LightweightPluginDaemonTest;
import com.google.gerrit.acceptance.PushOneCommit;
import com.google.gerrit.acceptance.TestPlugin;
import com.google.gerrit.acceptance.config.GerritConfig;
import com.google.gerrit.extensions.api.changes.HashtagsInput;
import com.google.gerrit.extensions.api.changes.ReviewInput;
import com.google.gerrit.index.IndexConfig;
import com.google.gerrit.index.query.Predicate;
import com.google.gerrit.index.query.QueryParseException;
import com.google.gerrit.server.CurrentUser;
import com.google.gerrit.server.config.AllProjectsNameProvider;
import com.google.gerrit.server.config.PluginConfigFactory;
import com.google.gerrit.server.index.change.ChangeIndexCollection;
import com.google.gerrit.server.query.change.ChangeData;
import com.google.gerrit.server.query.change.SubmitRequirementChangeQueryBuilder;
import com.google.inject.Inject;
import java.util.List;
import org.eclipse.jgit.lib.Config;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mock;

@TestPlugin(name = "task", sysModule = "com.googlesource.gerrit.plugins.task.Modules$Module")
public class PredicateCacheTest extends LightweightPluginDaemonTest {
  private static final String PLUGIN = "task";

  @Mock private CurrentUser currentUser;
  @Inject private SubmitRequirementChangeQueryBuilder srcqb;
  @Inject private ChangeIndexCollection indexes;
  @Inject private IndexConfig indexConfig;
  @Inject private PluginConfigFactory pluginConfigFactory;
  @Inject private AllProjectsNameProvider allProjectsNameProvider;
  @Inject private Config config;
  private TaskPluginConfiguration taskPluginConfiguration;
  private PredicateCache predicateCache;

  @Before
  public void setUp() {
    taskPluginConfiguration =
        new com.googlesource.gerrit.plugins.task.TaskPluginConfiguration(
            PLUGIN, config, pluginConfigFactory, allProjectsNameProvider);
    predicateCache =
        new com.googlesource.gerrit.plugins.task.PredicateCache(
            taskPluginConfiguration, currentUser, srcqb, indexes, indexConfig);
  }

  @Test
  public void isCacheableByBranchTest() throws Exception {
    assertThat(predicateCache.isCacheableByBranch("project:foo", true)).isTrue();
    assertThat(predicateCache.isCacheableByBranch("projects:foo", true)).isTrue();
    assertThat(predicateCache.isCacheableByBranch("branch:bar", true)).isTrue();

    assertThat(predicateCache.isCacheableByBranch("project:^foo", true)).isTrue();
    assertThat(predicateCache.isCacheableByBranch("branch:^bar", true)).isTrue();

    assertThat(predicateCache.isCacheableByBranch("project:foo branch:bar", true)).isTrue();
    assertThat(predicateCache.isCacheableByBranch("project:^foo branch:bar", true)).isTrue();
    assertThat(predicateCache.isCacheableByBranch("project:foo branch:^bar", true)).isTrue();

    assertThat(predicateCache.isCacheableByBranch("topic:baz", true)).isFalse();
    assertThat(predicateCache.isCacheableByBranch("label:Code-Review+1", true)).isFalse();
    assertThat(predicateCache.isCacheableByBranch("topic:baz project:foo", true)).isFalse();
  }

  @Test
  // The fake index matches in memory, so only a real backend shows the difference.
  @GerritConfig(name = "index.type", value = "lucene")
  public void fullTextMatchesChangeQueries() throws Exception {
    PushOneCommit.Result matching = createChange("[A:B] fix wifi", "a", "a");
    PushOneCommit.Result other = createChange("A B fix wifi", "b", "b");
    gApi.changes().id(matching.getChangeId()).topic("fulltext-benchmark");
    gApi.changes()
        .id(matching.getChangeId())
        .setHashtags(new HashtagsInput(ImmutableSet.of("fulltext-benchmark")));
    gApi.changes()
        .id(matching.getChangeId())
        .current()
        .review(new ReviewInput().message("[A:B] reviewed"));
    List<ChangeData> changes = ImmutableList.of(matching.getChange(), other.getChange());
    predicateCache.addChanges(changes);

    for (String query :
        ImmutableList.of(
            "message:A:B",
            "subject:A:B",
            "comment:reviewed",
            "author:" + admin.fullName(),
            "committer:" + admin.fullName(),
            "intopic:benchmark",
            "inhashtag:benchmark",
            "message:A:B OR message:zzqxnone OR subject:zzqxnone",
            "message:fix AND NOT message:A:B")) {
      List<Integer> expected =
          query("project:" + project.get() + " " + query).stream()
              .map(change -> change._number)
              .toList();
      assertWithMessage(query).that(expected).isNotEmpty();
      Predicate<ChangeData> positive = predicateCache.getPredicate(query, true);
      Predicate<ChangeData> negative =
          predicateCache.getPredicate("status:open AND -(" + query + ")", true);
      for (ChangeData change : changes) {
        boolean matches = expected.contains(change.getId().get());
        assertThat(positive.asMatchable().match(change)).isEqualTo(matches);
        assertThat(negative.asMatchable().match(change)).isEqualTo(!matches);
      }
    }

    Predicate<ChangeData> message = predicateCache.getPredicate("message:A:B", true);
    assertThat(message.asMatchable().match(matching.getChange())).isTrue();
    assertThat(message.asMatchable().match(other.getChange())).isFalse();

    QueryParseException invalid =
        assertThrows(
            QueryParseException.class, () -> predicateCache.getPredicate("message:\"!!!\"", true));
    assertThat(invalid).hasMessageThat().contains("Cannot create full-text query");
  }
}
