package games.strategy.triplea.ai.llm;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import games.strategy.engine.data.GameData;
import games.strategy.engine.data.GamePlayer;
import games.strategy.triplea.ai.pro.logging.ProLogger;
import games.strategy.triplea.attachments.PoliticalActionAttachment;
import games.strategy.triplea.delegate.Matches;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * When a player may, must or must not declare war on another: player → target → {@link Rule}. Each
 * rule is a JSON object with exactly one key:
 *
 * <ul>
 *   <li>{@code {"declareRound": 3}}: never before round 3, always in round 3 if the engine allows
 *       it, ProAi's own choice afterwards.
 *   <li>{@code {"never": true}}: never declares. The target may still declare on the player.
 *   <li>{@code {"waitFor": "Name"}}: may not declare until {@code Name} and the target are at war,
 *       whoever started it; ProAi's own choice afterwards.
 * </ul>
 *
 * <p>Applied to the actions ProAi has already chosen, so it never changes how many random draws the
 * politics step makes.
 */
public record LlmWarSchedule(Map<String, Map<String, Rule>> players, String fingerprint) {
  public static final String FILE_PROPERTY = "triplea.ai.llm.warScheduleFile";
  static final LlmWarSchedule NONE = new LlmWarSchedule(Map.of(), "none");

  /** What a rule asks for right now. */
  enum Stance {
    BLOCK,
    DECLARE,
    PROAI_DECIDES
  }

  /** One player's rule for one target. */
  sealed interface Rule {
    Stance stance(GamePlayer target, GameData data);
  }

  record DeclareRound(int round) implements Rule {
    @Override
    public Stance stance(final GamePlayer target, final GameData data) {
      final int now = data.getSequence().getRound();
      if (now < round) {
        return Stance.BLOCK;
      }
      return now == round ? Stance.DECLARE : Stance.PROAI_DECIDES;
    }
  }

  record Never() implements Rule {
    @Override
    public Stance stance(final GamePlayer target, final GameData data) {
      return Stance.BLOCK;
    }
  }

  record WaitFor(String playerName) implements Rule {
    @Override
    public Stance stance(final GamePlayer target, final GameData data) {
      final GamePlayer leader = data.getPlayerList().getPlayerId(playerName);
      return data.getRelationshipTracker().isAtWar(leader, target)
          ? Stance.PROAI_DECIDES
          : Stance.BLOCK;
    }
  }

  public static LlmWarSchedule fromSystemProperty(final GameData data) throws IOException {
    final String file = System.getProperty(FILE_PROPERTY);
    return file == null ? NONE : load(Path.of(file), data);
  }

  public static LlmWarSchedule load(final Path file, final GameData data) throws IOException {
    final LlmJsonFile json = LlmJsonFile.read(file, "war schedule");
    final Map<String, Map<String, Rule>> players = new TreeMap<>();
    for (final var entry : json.root().entrySet()) {
      final String player = requirePlayer(entry.getKey(), data);
      if (!entry.getValue().isJsonObject()) {
        throw new IllegalArgumentException("War schedule for " + player + " must be an object");
      }
      final Map<String, Rule> rules = new TreeMap<>();
      for (final var rule : entry.getValue().getAsJsonObject().entrySet()) {
        final String target = requirePlayer(rule.getKey(), data);
        if (target.equals(player)) {
          throw new IllegalArgumentException(player + " cannot be scheduled against itself");
        }
        rules.put(target, parseRule(player, target, rule.getValue(), data));
      }
      players.put(player, Map.copyOf(rules));
    }
    return new LlmWarSchedule(Map.copyOf(players), json.fingerprint());
  }

  private static Rule parseRule(
      final String player, final String target, final JsonElement value, final GameData data) {
    final String where = "War rule " + player + " -> " + target;
    if (!value.isJsonObject() || value.getAsJsonObject().size() != 1) {
      throw new IllegalArgumentException(where + " must be an object with exactly one key");
    }
    final JsonObject rule = value.getAsJsonObject();
    final String kind = rule.keySet().iterator().next();
    final JsonElement argument = rule.get(kind);
    if (!argument.isJsonPrimitive()) {
      throw new IllegalArgumentException(where + " has an invalid value for " + kind);
    }
    final var primitive = argument.getAsJsonPrimitive();
    switch (kind) {
      case "declareRound" -> {
        if (primitive.isNumber()) {
          return new DeclareRound(parseRound(where, primitive.getAsBigDecimal()));
        }
      }
      case "never" -> {
        if (primitive.isBoolean() && primitive.getAsBoolean()) {
          return new Never();
        }
      }
      case "waitFor" -> {
        if (primitive.isString()) {
          final String leader = requirePlayer(primitive.getAsString(), data);
          if (leader.equals(player) || leader.equals(target)) {
            throw new IllegalArgumentException(where + " must wait for a third player");
          }
          return new WaitFor(leader);
        }
      }
      default -> throw new IllegalArgumentException(where + " has unknown key " + kind);
    }
    throw new IllegalArgumentException(where + " has an invalid value for " + kind);
  }

  private static int parseRound(final String where, final BigDecimal value) {
    final int round;
    try {
      round = value.intValueExact();
    } catch (final ArithmeticException e) {
      throw new IllegalArgumentException(where + " needs a whole round number", e);
    }
    if (round < 1) {
      throw new IllegalArgumentException(where + " needs a round of 1 or later");
    }
    return round;
  }

  private static String requirePlayer(final String name, final GameData data) {
    if (data.getPlayerList().getPlayerId(name) == null) {
      throw new IllegalArgumentException("Unknown war schedule player: " + name);
    }
    return name;
  }

  /**
   * Removes blocked declarations from ProAi's choice and puts a due one first. Returns {@code
   * chosen} itself when the player has no rules.
   *
   * @param validWarActions the declarations the engine allows the player right now
   */
  List<PoliticalActionAttachment> apply(
      final GamePlayer player,
      final List<PoliticalActionAttachment> validWarActions,
      final List<PoliticalActionAttachment> chosen,
      final GameData data) {
    final Map<String, Rule> rules = players.getOrDefault(player.getName(), Map.of());
    if (rules.isEmpty()) {
      return chosen;
    }
    final List<PoliticalActionAttachment> result = new ArrayList<>(chosen);
    // Name order, so a schedule with several targets always acts in the same order.
    for (final var entry : new TreeMap<>(rules).entrySet()) {
      final GamePlayer target = data.getPlayerList().getPlayerId(entry.getKey());
      final Stance stance = entry.getValue().stance(target, data);
      if (stance == Stance.BLOCK
          && result.removeIf(action -> startsWar(action, player, target, data))) {
        ProLogger.info("War schedule: blocked " + player.getName() + " on " + target.getName());
      } else if (stance == Stance.DECLARE
          && result.stream().noneMatch(action -> startsWar(action, player, target, data))) {
        validWarActions.stream()
            .filter(action -> startsWar(action, player, target, data))
            .findFirst()
            .ifPresent(
                action -> {
                  result.add(0, action);
                  ProLogger.info(
                      "War schedule: declared " + player.getName() + " on " + target.getName());
                });
      }
    }
    return result;
  }

  private static boolean startsWar(
      final PoliticalActionAttachment action,
      final GamePlayer player,
      final GamePlayer target,
      final GameData data) {
    return !data.getRelationshipTracker().isAtWar(player, target)
        && action.getRelationshipChanges().stream()
            .anyMatch(
                change ->
                    Matches.relationshipTypeIsAtWar().test(change.relationshipType)
                        && (change.player1.equals(player) && change.player2.equals(target)
                            || change.player1.equals(target) && change.player2.equals(player)));
  }
}
