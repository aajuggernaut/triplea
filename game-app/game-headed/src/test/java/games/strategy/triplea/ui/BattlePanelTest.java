package games.strategy.triplea.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.awt.Dimension;
import org.junit.jupiter.api.Test;

final class BattlePanelTest {
  @Test
  void shouldAllowBattleWindowToShrinkBelowContentFitSize() {
    final Dimension contentFitSize = new Dimension(1508, 900);

    assertNotEquals(BattlePanel.MINIMUM_BATTLE_WINDOW_DEFAULT_WIDTH, contentFitSize.width);
    assertNotEquals(BattlePanel.MINIMUM_BATTLE_WINDOW_DEFAULT_HEIGHT, contentFitSize.height);

    final Dimension minimumSize = BattlePanel.getMinimumBattleWindowSize(contentFitSize);

    assertEquals(
        new Dimension(
            BattlePanel.MINIMUM_BATTLE_WINDOW_DEFAULT_WIDTH,
            BattlePanel.MINIMUM_BATTLE_WINDOW_DEFAULT_HEIGHT),
        minimumSize);
  }

  @Test
  void keepMinimumWindowDimensionWhenSmallerThanDefault() {
    final Dimension contentFitSize = new Dimension(760, 570);

    final Dimension minimumSize = BattlePanel.getMinimumBattleWindowSize(contentFitSize);

    assertEquals(contentFitSize, minimumSize);
  }

  @Test
  void defaultSizeFitsAboveTheTaskbar() {
    // 2560x1440 at 150% scaling is 1707x960; a 48px taskbar leaves 1707x912.
    final Dimension usableScreen = new Dimension(1707, 912);

    final Dimension defaultSize = BattlePanel.getDefaultBattleWindowSize(48, 48, 6, usableScreen);

    assertEquals(new Dimension(1508, 866), defaultSize);
  }

  @Test
  void defaultSizeIsUncappedOnALargeScreen() {
    final Dimension defaultSize =
        BattlePanel.getDefaultBattleWindowSize(48, 48, 6, new Dimension(2560, 1400));

    assertEquals(new Dimension(1508, 900), defaultSize);
  }

  @Test
  void opensAtDefaultSizeWhenNothingIsSaved() {
    final Dimension defaultSize = new Dimension(1508, 866);

    assertEquals(
        defaultSize,
        BattlePanel.chooseInitialBattleWindowSize(
            null, defaultSize, new Dimension(800, 600), new Dimension(1707, 912)));
  }

  @Test
  void opensAtTheSavedSize() {
    final Dimension savedSize = new Dimension(1100, 700);

    assertEquals(
        savedSize,
        BattlePanel.chooseInitialBattleWindowSize(
            savedSize,
            new Dimension(1508, 866),
            new Dimension(800, 600),
            new Dimension(1707, 912)));
  }

  @Test
  void savedSizeIsClampedToTheScreenAndTheMinimum() {
    final Dimension minimumSize = new Dimension(800, 600);
    final Dimension usableScreen = new Dimension(1707, 912);

    assertEquals(
        new Dimension(1707, 912),
        BattlePanel.chooseInitialBattleWindowSize(
            new Dimension(2400, 1300), new Dimension(1508, 866), minimumSize, usableScreen));
    assertEquals(
        minimumSize,
        BattlePanel.chooseInitialBattleWindowSize(
            new Dimension(300, 200), new Dimension(1508, 866), minimumSize, usableScreen));
  }
}
