package games.strategy.triplea.ai.llm;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** A strictly parsed JSON object; the fingerprint identifies the exact source bytes. */
record LlmJsonFile(JsonObject root, String fingerprint) {

  /**
   * Reads a file whose root is an object keyed by player name.
   *
   * @param label what the file holds, for error messages
   */
  static LlmJsonFile read(final Path file, final String label) throws IOException {
    final byte[] bytes = Files.readAllBytes(file);
    final JsonElement root;
    try {
      root =
          new GsonBuilder()
              .setStrictness(Strictness.STRICT)
              .create()
              .fromJson(new String(bytes, StandardCharsets.UTF_8), JsonElement.class);
    } catch (final RuntimeException e) {
      throw new IllegalArgumentException("Invalid " + label + " JSON: " + e.getMessage(), e);
    }
    if (root == null || !root.isJsonObject()) {
      throw new IllegalArgumentException(label + " must be a JSON object keyed by player name");
    }
    return new LlmJsonFile(root.getAsJsonObject(), sha256(bytes).substring(0, 9));
  }

  private static String sha256(final byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (final NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
