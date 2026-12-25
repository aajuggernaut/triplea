package games.strategy.triplea.ai.llm;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import games.strategy.engine.data.GameData;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

/** Validated, immutable, name-keyed priorities. The digest identifies the exact source bytes. */
public record LlmTerritoryHints(Map<String, Map<String, Double>> players, String fingerprint) {
  public static final String FILE_PROPERTY = "triplea.ai.llm.hintsFile";

  public static LlmTerritoryHints fromSystemProperty(final GameData data) throws IOException {
    final String file = System.getProperty(FILE_PROPERTY);
    return file == null ? new LlmTerritoryHints(Map.of(), "none") : load(Path.of(file), data);
  }

  public static LlmTerritoryHints load(final Path file, final GameData data) throws IOException {
    final LlmJsonFile json = LlmJsonFile.read(file, "hints");
    final Map<String, Map<String, Double>> players = new TreeMap<>();
    for (final var entry : json.root().entrySet()) {
      if (data.getPlayerList().getPlayerId(entry.getKey()) == null) {
        throw new IllegalArgumentException("Unknown hints player: " + entry.getKey());
      }
      if (!entry.getValue().isJsonObject()) {
        throw new IllegalArgumentException("Hints for " + entry.getKey() + " must be an object");
      }
      final JsonObject territories = entry.getValue().getAsJsonObject();
      final Map<String, Double> weights = new TreeMap<>();
      for (final var territory : territories.entrySet()) {
        if (data.getMap().getTerritoryOrNull(territory.getKey()) == null) {
          throw new IllegalArgumentException("Unknown hints territory: " + territory.getKey());
        }
        final JsonElement value = territory.getValue();
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
          throw new IllegalArgumentException("Hint weight must be numeric: " + territory.getKey());
        }
        final double weight = value.getAsDouble();
        if (!Double.isFinite(weight) || weight <= 0) {
          throw new IllegalArgumentException(
              "Hint weight must be finite and positive: " + territory.getKey());
        }
        weights.put(territory.getKey(), weight);
      }
      players.put(entry.getKey(), Map.copyOf(weights));
    }
    return new LlmTerritoryHints(Map.copyOf(players), json.fingerprint());
  }

  public Map<String, Double> forPlayer(final String name) {
    return players.getOrDefault(name, Map.of());
  }
}
