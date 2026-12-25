package games.strategy.triplea.ai.llm;

import static games.strategy.triplea.delegate.MockDelegateBridge.newDelegateBridge;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import games.strategy.engine.data.GameData;
import games.strategy.engine.data.GamePlayer;
import games.strategy.engine.data.changefactory.ChangeFactory;
import games.strategy.engine.player.Player;
import games.strategy.engine.player.PlayerBridge;
import games.strategy.engine.random.DeterministicRun;
import games.strategy.triplea.ai.pro.ProAi;
import games.strategy.triplea.attachments.PoliticalActionAttachment;
import games.strategy.triplea.settings.ClientSetting;
import games.strategy.triplea.xml.TestMapGameData;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.sonatype.goodies.prefs.memory.MemoryPreferences;

class LlmWarScheduleTest {
  private static final String R3 =
      "{\"Germans\":{\"Russians\":{\"declareRound\":3}},"
          + "\"Italians\":{\"Russians\":{\"waitFor\":\"Germans\"}}}";
  private static final String HOLD =
      "{\"Germans\":{\"Russians\":{\"never\":true}},"
          + "\"Italians\":{\"Russians\":{\"waitFor\":\"Germans\"}}}";

  @TempDir Path temp;
  private final GameData data = TestMapGameData.GLOBAL1940.getGameData();
  private final GamePlayer germans = player(data, "Germans");
  private final GamePlayer italians = player(data, "Italians");
  private final GamePlayer russians = player(data, "Russians");

  private static GamePlayer player(final GameData data, final String name) {
    return data.getPlayerList().getPlayerId(name);
  }

  private Path write(final String json) throws IOException {
    return Files.writeString(temp.resolve("war.json"), json);
  }

  private static void setRound(final GameData data, final int round, final GamePlayer player) {
    data.getSequence().setRoundAndStep(round, "Politics", player);
    assertThat(data.getSequence().getRound(), is(round));
  }

  private static void goToWar(final GameData data, final GamePlayer p1, final GamePlayer p2) {
    data.performChange(
        ChangeFactory.relationshipChange(
            p1,
            p2,
            data.getRelationshipTracker().getRelationshipType(p1, p2),
            data.getRelationshipTypeList().getRelationshipType("War")));
  }

  @Nested
  class Loading {
    @Test
    void acceptsEveryRuleAndFingerprintsTheExactBytes() throws IOException {
      final LlmWarSchedule schedule = LlmWarSchedule.load(write(R3), data);
      assertThat(
          schedule.players().get("Germans").get("Russians"),
          is(new LlmWarSchedule.DeclareRound(3)));
      assertThat(
          schedule.players().get("Italians").get("Russians"),
          is(new LlmWarSchedule.WaitFor("Germans")));
      assertThat(
          LlmWarSchedule.load(write(HOLD), data).players().get("Germans").get("Russians"),
          is(new LlmWarSchedule.Never()));
      assertThat(schedule.fingerprint().matches("[0-9a-f]{9}"), is(true));
      assertThat(
          LlmWarSchedule.load(write(R3 + "\n"), data).fingerprint(), not(schedule.fingerprint()));
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
          "not json",
          "[]",
          "null",
          "{\"Germans\":3}",
          "{\"Nobody\":{\"Russians\":{\"never\":true}}}",
          "{\"Germans\":{\"Nobody\":{\"never\":true}}}",
          "{\"Germans\":{\"Germans\":{\"never\":true}}}",
          "{\"Germans\":{\"Russians\":3}}",
          "{\"Germans\":{\"Russians\":{}}}",
          "{\"Germans\":{\"Russians\":{\"never\":true,\"declareRound\":3}}}",
          "{\"Germans\":{\"Russians\":{\"declare\":3}}}",
          "{\"Germans\":{\"Russians\":{\"declareRound\":0}}}",
          "{\"Germans\":{\"Russians\":{\"declareRound\":2.5}}}",
          "{\"Germans\":{\"Russians\":{\"declareRound\":\"3\"}}}",
          "{\"Germans\":{\"Russians\":{\"declareRound\":null}}}",
          "{\"Germans\":{\"Russians\":{\"never\":false}}}",
          "{\"Germans\":{\"Russians\":{\"waitFor\":\"Nobody\"}}}",
          "{\"Germans\":{\"Russians\":{\"waitFor\":\"Germans\"}}}",
          "{\"Germans\":{\"Russians\":{\"waitFor\":\"Russians\"}}}",
          "{\"Germans\":{\"Russians\":{\"waitFor\":true}}}"
        })
    void rejectsInvalidSchedules(final String json) throws IOException {
      final Path file = write(json);
      assertThrows(IllegalArgumentException.class, () -> LlmWarSchedule.load(file, data));
    }
  }

  @Nested
  class Apply {
    private final PoliticalActionAttachment germansOnRussians = declaration(germans, russians);
    private final PoliticalActionAttachment germansOnChinese =
        declaration(germans, player(data, "Chinese"));
    private final PoliticalActionAttachment italiansOnRussians = declaration(italians, russians);

    private PoliticalActionAttachment declaration(final GamePlayer from, final GamePlayer target) {
      return PoliticalActionAttachment.getPoliticalActionAttachments(from).stream()
          .filter(
              action ->
                  action.getRelationshipChanges().stream()
                      .anyMatch(
                          change ->
                              change.player1.equals(from)
                                  && change.player2.equals(target)
                                  && change.relationshipType.getName().equals("War")))
          .findFirst()
          .orElseThrow();
    }

    private List<PoliticalActionAttachment> germanActions(
        final String json, final int round, final PoliticalActionAttachment... chosen)
        throws IOException {
      setRound(data, round, germans);
      return LlmWarSchedule.load(write(json), data)
          .apply(germans, List.of(germansOnChinese, germansOnRussians), List.of(chosen), data);
    }

    @Test
    void blocksOnlyTheScheduledTargetBeforeItsRound() throws IOException {
      assertThat(germanActions(R3, 2, germansOnRussians), is(empty()));
      assertThat(
          germanActions(R3, 2, germansOnRussians, germansOnChinese), contains(germansOnChinese));
      assertThat(germanActions(R3, 2), is(empty()));
    }

    @Test
    void declaresInItsRoundOnceAndFirst() throws IOException {
      assertThat(germanActions(R3, 3), contains(germansOnRussians));
      assertThat(germanActions(R3, 3, germansOnRussians), contains(germansOnRussians));
      assertThat(
          germanActions(R3, 3, germansOnChinese), contains(germansOnRussians, germansOnChinese));
    }

    @Test
    void leavesLaterRoundsToProAi() throws IOException {
      assertThat(germanActions(R3, 4), is(empty()));
      assertThat(germanActions(R3, 4, germansOnRussians), contains(germansOnRussians));
    }

    @Test
    void neverBlocksInEveryRound() throws IOException {
      assertThat(germanActions(HOLD, 1, germansOnRussians), is(empty()));
      assertThat(germanActions(HOLD, 16, germansOnRussians), is(empty()));
    }

    @Test
    void doesNotDeclareWhenAlreadyAtWarOrWhenTheEngineDoesNotAllowIt() throws IOException {
      setRound(data, 3, germans);
      final LlmWarSchedule schedule = LlmWarSchedule.load(write(R3), data);
      assertThat(schedule.apply(germans, List.of(germansOnChinese), List.of(), data), is(empty()));
      goToWar(data, germans, russians);
      assertThat(schedule.apply(germans, List.of(germansOnRussians), List.of(), data), is(empty()));
    }

    @Test
    void waiterFollowsTheWarWhoeverStartedIt() throws IOException {
      final LlmWarSchedule schedule = LlmWarSchedule.load(write(R3), data);
      final List<PoliticalActionAttachment> chosen = List.of(italiansOnRussians);
      setRound(data, 5, italians);
      assertThat(schedule.apply(italians, chosen, chosen, data), is(empty()));
      goToWar(data, russians, germans);
      assertThat(schedule.apply(italians, chosen, chosen, data), contains(italiansOnRussians));
      assertThat(schedule.apply(italians, chosen, List.of(), data), is(empty()));
    }

    @Test
    void playersWithoutRulesKeepTheirOwnList() throws IOException {
      final List<PoliticalActionAttachment> chosen = new ArrayList<>(List.of(germansOnRussians));
      assertThat(
          LlmWarSchedule.NONE.apply(germans, chosen, chosen, data), is(sameInstance(chosen)));
      assertThat(
          LlmWarSchedule.load(write(R3), data)
              .apply(player(data, "Japanese"), chosen, chosen, data),
          is(sameInstance(chosen)));
    }
  }

  /** The real politics step: ProAi chooses, the bridge adjusts, the delegate performs. */
  @Nested
  class PoliticsStep {
    private static final int SEEDS = 12;

    @BeforeEach
    void setUp() {
      ClientSetting.setPreferences(new MemoryPreferences());
    }

    @AfterEach
    void tearDown() {
      System.clearProperty(LlmWarSchedule.FILE_PROPERTY);
      DeterministicRun.disable();
      ProAi.drainSharedCalculator().join();
    }

    /** What one politics step did, and the random draw that would have come next. */
    private record Outcome(boolean atWar, String relationships, double nextDraw) {}

    private Outcome play(final ProAi ai, final String name, final int round, final long seed) {
      final GameData game = TestMapGameData.GLOBAL1940.getGameData();
      final GamePlayer actor = player(game, name);
      setRound(game, round, actor);
      final var bridge = newDelegateBridge(actor);
      final Player acceptsEverything = mock(Player.class);
      when(acceptsEverything.acceptAction(any(), anyString(), anyBoolean())).thenReturn(true);
      when(bridge.getRemotePlayer(any())).thenReturn(acceptsEverything);
      game.getPoliticsDelegate().setDelegateBridgeAndPlayer(bridge);
      final PlayerBridge playerBridge = mock(PlayerBridge.class);
      when(playerBridge.getGameData()).thenReturn(game);
      ai.initialize(playerBridge, actor);

      DeterministicRun.enable(seed);
      DeterministicRun.beginStepPolicyScope(round, name + "Politics");
      ai.politicalActions();
      final StringBuilder relationships = new StringBuilder();
      for (final GamePlayer p1 : game.getPlayerList().getPlayers()) {
        for (final GamePlayer p2 : game.getPlayerList().getPlayers()) {
          if (!p1.equals(p2)) {
            relationships.append(
                game.getRelationshipTracker().getRelationshipType(p1, p2).getName());
          }
        }
      }
      return new Outcome(
          game.getRelationshipTracker().isAtWar(actor, player(game, "Russians")),
          relationships.toString(),
          DeterministicRun.nextDouble());
    }

    private Outcome stock(final String name, final int round, final long seed) {
      return play(new ProAi(name, "Hard AI"), name, round, seed);
    }

    private Outcome bridge(final String name, final int round, final long seed) {
      return play(new LlmBridgeAi(name, "LLM Bridge (AI)"), name, round, seed);
    }

    @Test
    void scheduleDecidesTheWarWithoutChangingTheRandomDraws() throws IOException {
      int stockWars = 0;
      System.setProperty(LlmWarSchedule.FILE_PROPERTY, write(R3).toString());
      for (long seed = 0; seed < SEEDS; seed++) {
        final Outcome stockEarly = stock("Germans", 2, seed);
        final Outcome blocked = bridge("Germans", 2, seed);
        assertThat("blocked, seed " + seed, blocked.atWar(), is(false));
        assertThat("draws, seed " + seed, blocked.nextDraw(), is(stockEarly.nextDraw()));

        final Outcome stockDue = stock("Germans", 3, seed);
        final Outcome declared = bridge("Germans", 3, seed);
        assertThat("declared, seed " + seed, declared.atWar(), is(true));
        assertThat("draws, seed " + seed, declared.nextDraw(), is(stockDue.nextDraw()));

        assertThat("waiting, seed " + seed, bridge("Italians", 3, seed).atWar(), is(false));
        stockWars += (stockEarly.atWar() ? 1 : 0) + (stockDue.atWar() ? 1 : 0);
      }
      // Both kinds of step were exercised: ProAi chose the war itself in some and not in others.
      assertThat(stockWars > 0 && stockWars < 2 * SEEDS, is(true));
    }

    @Test
    void withoutScheduleTheBridgePlaysStockPolitics() {
      for (long seed = 0; seed < SEEDS; seed++) {
        assertThat(bridge("Germans", 2, seed), is(stock("Germans", 2, seed)));
      }
    }

    @Test
    void scheduleIsLatchedAndAnInvalidOneIsIgnored() throws IOException {
      final Path file = write("bad");
      System.setProperty(LlmWarSchedule.FILE_PROPERTY, file.toString());
      final LlmBridgeAi ai = new LlmBridgeAi("Germans", "LLM Bridge (AI)");
      final List<PoliticalActionAttachment> chosen = List.of();
      assertThat(
          ai.adjustPoliticalActions(germans, List.of(), chosen, data), is(sameInstance(chosen)));
      write(R3);
      setRound(data, 3, germans);
      final List<PoliticalActionAttachment> valid =
          PoliticalActionAttachment.getPoliticalActionAttachments(germans).stream().toList();
      assertThat(ai.adjustPoliticalActions(germans, valid, chosen, data), hasSize(0));
      assertThat(
          new LlmBridgeAi("Germans", "LLM Bridge (AI)")
              .adjustPoliticalActions(germans, valid, chosen, data),
          hasSize(1));
    }
  }
}
