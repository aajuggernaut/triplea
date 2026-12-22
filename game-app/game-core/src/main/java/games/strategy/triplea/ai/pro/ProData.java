package games.strategy.triplea.ai.pro;

import games.strategy.engine.data.GameData;
import games.strategy.engine.data.GamePlayer;
import games.strategy.engine.data.GameState;
import games.strategy.engine.data.Territory;
import games.strategy.engine.data.Unit;
import games.strategy.engine.data.UnitType;
import games.strategy.triplea.Properties;
import games.strategy.triplea.ai.pro.data.ProPurchaseOption;
import games.strategy.triplea.ai.pro.data.ProPurchaseOptionMap;
import games.strategy.triplea.ai.pro.data.ProTerritory;
import games.strategy.triplea.ai.pro.util.ProObjectiveValueUtils;
import games.strategy.triplea.attachments.TerritoryAttachment;
import games.strategy.triplea.delegate.Matches;
import games.strategy.triplea.util.TuvCostsCalculator;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import lombok.Getter;
import org.triplea.java.collections.CollectionUtils;
import org.triplea.java.collections.IntegerMap;

/** Pro AI data. */
@Getter
public final class ProData {
  /** Turns on behavior still under evaluation; only the "Hard Beta" AI sets it. */
  private final boolean beta;

  // Default values
  private boolean isSimulation = false;
  private double winPercentage = 95;
  private double minWinPercentage = 75;
  private @Nullable Territory myCapital = null;
  private List<Territory> myUnitTerritories = new ArrayList<>();
  private Map<Unit, Territory> unitTerritoryMap = new HashMap<>();
  private IntegerMap<UnitType> unitValueMap = new IntegerMap<>();
  private @Nullable ProPurchaseOptionMap purchaseOptions = null;
  // If we purchased units this turn that consume other units, these are the units selected to be
  // consumed. These are already located at the factory locations, so should not be moved. In the
  // future, we could add logic about moving such units to factory territories from elsewhere.
  private final Set<Unit> unitsToBeConsumed = new HashSet<>();
  private double minCostPerHitPoint = Double.MAX_VALUE;
  // National-objective income attributable to each territory, in PUs. Computed per turn rather
  // than cached statically: ProAi instances outlive a single game in batch evaluation, so a static
  // cache would serve one game's territories to the next.
  private Map<Territory, Double> objectiveValues = Map.of();
  private Map<String, Double> territoryWeights = Map.of();

  private AbstractProAi proAi;
  private GameData data;
  private GamePlayer player;

  /**
   * The PTV-specific behaviours enabled for this bot. Empty for stock ProAi, Hard Beta and FastAi;
   * for {@link games.strategy.triplea.ai.pro.PtvProAi} it is whatever {@link PtvFeature#selected()}
   * says, which is everything unless a run narrowed it. This is what lets the evaluation harness
   * run a patched bot against a stock one inside a single game, which is the only way to attribute
   * a change to the patch rather than to the map or the dice.
   */
  private final Set<PtvFeature> ptvFeatures;

  public ProData() {
    this(false);
  }

  public ProData(final boolean beta) {
    this(beta, false);
  }

  public ProData(final boolean beta, final boolean ptvFeatures) {
    this.beta = beta;
    this.ptvFeatures = ptvFeatures ? PtvFeature.selected() : EnumSet.noneOf(PtvFeature.class);
  }

  /** Whether one specific PTV behaviour is enabled. */
  public boolean isPtvFeature(final PtvFeature feature) {
    return ptvFeatures.contains(feature);
  }

  public void initialize(final AbstractProAi proAi) {
    hiddenInitialize(proAi, proAi.getGameData(), proAi.getGamePlayer(), false);
  }

  public void initializeSimulation(
      final AbstractProAi proAi, final GameData data, final GamePlayer player) {
    hiddenInitialize(proAi, data, player, true);
  }

  /**
   * Whether combat move may land behind a sea battle it fights in the same turn. Only Hard Beta
   * does this, for every player.
   */
  public boolean canLandBehindSeaBattle() {
    return beta;
  }

  public Territory getUnitTerritory(final Unit unit) {
    return unitTerritoryMap.get(unit);
  }

  public int getUnitValue(final UnitType type) {
    return unitValueMap.getInt(type);
  }

  public boolean hasTerritoryWeights(final GamePlayer forPlayer) {
    // Empty first: a ProData that was never initialized (unit tests) has no player.
    return !territoryWeights.isEmpty() && forPlayer.equals(player);
  }

  public double getTerritoryWeight(final GamePlayer forPlayer, final Territory territory) {
    return hasTerritoryWeights(forPlayer)
        ? territoryWeights.getOrDefault(territory.getName(), 1.0)
        : 1.0;
  }

  private void hiddenInitialize(
      final AbstractProAi proAi,
      final GameData data,
      final GamePlayer player,
      final boolean isSimulation) {
    this.proAi = proAi;
    this.data = data;
    this.player = player;
    this.isSimulation = isSimulation;
    // Upstream's unit tests initialize a simulation with no AI behind it.
    territoryWeights = proAi == null ? Map.of() : Map.copyOf(proAi.getTerritoryWeights(player));

    if (!Properties.getLowLuck(data.getProperties())) {
      winPercentage = 90;
      minWinPercentage = 65;
    }
    myCapital =
        TerritoryAttachment.getFirstOwnedCapitalOrFirstUnownedCapital(player, data.getMap())
            .orElse(null);
    myUnitTerritories =
        CollectionUtils.getMatches(
            data.getMap().getTerritories(), Matches.territoryHasUnitsOwnedBy(player));
    unitTerritoryMap = newUnitTerritoryMap(data);
    unitValueMap = new TuvCostsCalculator().getCostsForTuv(player);
    purchaseOptions = new ProPurchaseOptionMap(player, data, beta);
    minCostPerHitPoint = getMinCostPerHitPoint(purchaseOptions.getLandOptions());
    // Recomputed every turn rather than cached: marginal objective value depends on who currently
    // holds what, so it changes as the board does.
    objectiveValues =
        isPtvFeature(PtvFeature.OBJECTIVE_VALUE)
            ? ProObjectiveValueUtils.findObjectiveValues(data, player)
            : Map.of();
  }

  private static Map<Unit, Territory> newUnitTerritoryMap(final GameState data) {
    final Map<Unit, Territory> unitTerritoryMap = new HashMap<>();
    for (final Territory t : data.getMap().getTerritories()) {
      for (final Unit u : t.getUnits()) {
        unitTerritoryMap.put(u, t);
      }
    }
    return unitTerritoryMap;
  }

  private double getMinCostPerHitPoint(final List<ProPurchaseOption> landPurchaseOptions) {
    double minCostPerHitPoint = Double.MAX_VALUE;
    for (final ProPurchaseOption ppo : landPurchaseOptions) {
      if (ppo.getCostPerHitPoint() < minCostPerHitPoint) {
        minCostPerHitPoint = ppo.getCostPerHitPoint();
      }
    }
    return minCostPerHitPoint;
  }

  public ProTerritory getProTerritory(Map<Territory, ProTerritory> moveMap, Territory t) {
    return moveMap.computeIfAbsent(t, k -> new ProTerritory(t, this));
  }
}
