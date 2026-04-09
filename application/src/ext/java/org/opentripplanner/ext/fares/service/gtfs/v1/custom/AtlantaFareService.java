package org.opentripplanner.ext.fares.service.gtfs.v1.custom;

import com.google.common.collect.LinkedHashMultimap;
import com.google.common.collect.Multimap;
import java.time.Duration;
import java.util.Collection;
import java.util.Currency;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;
import org.opentripplanner.ext.fares.model.FareRuleSet;
import org.opentripplanner.ext.fares.service.gtfs.v1.DefaultFareService;
import org.opentripplanner.model.fare.FareOffer;
import org.opentripplanner.model.fare.FareProduct;
import org.opentripplanner.model.fare.ItineraryFare;
import org.opentripplanner.model.plan.Itinerary;
import org.opentripplanner.model.plan.Leg;
import org.opentripplanner.routing.core.FareType;
import org.opentripplanner.transit.model.basic.Money;
import org.opentripplanner.core.model.id.FeedScopedId;
import org.opentripplanner.ext.flex.FlexibleTransitLeg;
import org.opentripplanner.model.plan.leg.ScheduledTransitLeg;

public class AtlantaFareService extends DefaultFareService {

  private static final Currency USD = Currency.getInstance("USD");
  private static final String REGION_ID = "atlanta";

  // Feed IDs
  public static final String MARTA_FEED_ID = "MARTA";
  public static final String COBB_FEED_ID = "CobbLinc";
  public static final String GWINNETT_FEED_ID = "GwinnettCountyTransit";
  public static final String XPRESS_FEED_ID = "Xpress";

  // Agency-specific base fares
  private static final Money MARTA_FARE = Money.usDollars(2.50f);
  private static final Money COBB_FARE = Money.usDollars(2.50f);
  private static final Money GWINNETT_FARE = Money.usDollars(2.50f);
  private static final Money XPRESS_GREEN_FARE = Money.usDollars(3.00f);
  private static final Money XPRESS_BLUE_FARE = Money.usDollars(4.00f);
  private static final Money STREETCAR_FARE = Money.usDollars(1.00f);

  // Transfer window
  private static final Duration TRANSFER_WINDOW = Duration.ofHours(3);

  // Xpress routes entirely within Blue Zone
  private static final Set<String> XPRESS_BLUE_ROUTES = Set.of(
    "411", "412", "413", "414", "419", "453", "476", "484"
  );

  // Xpress routes entirely within Green Zone
  private static final Set<String> XPRESS_GREEN_ROUTES = Set.of(
    "401", "426", "441", "463"
  );

  // Xpress routes with stops in both Blue and Green Zones and corresponding stop IDs
  private static final Set<String> XPRESS_SPLIT_ROUTES = Set.of("415", "416", "430");
  private static final Set<String> SPLIT_ROUTE_BLUE_STOP_IDS = Set.of("416", "332", "199", "208");
  private static final Set<String> SPLIT_ROUTE_GREEN_STOP_IDS = Set.of("420", "214");

  // Streetcar short names (case-insensitive comparison)
  private static final Set<String> STREETCAR_SHORT_NAMES = Set.of("atlsc", "sc");

  private enum RideType {
    MARTA,
    STREETCAR,
    COBB,
    GWINNETT,
    XPRESS_GREEN,
    XPRESS_BLUE,
    OTHER,
  }

  @Override
  public ItineraryFare calculateFares(Itinerary itinerary) {
    var legs = itinerary
      .legs()
      .stream()
      .filter(l -> l instanceof ScheduledTransitLeg || l instanceof FlexibleTransitLeg)
      .toList();

    if (legs.isEmpty()) {
      return null;
    }

    var fare = ItineraryFare.empty();
    // Calculate the standard Breeze fare
    fare.add(calculateFaresForType(USD, FareType.electronicRegular, legs, List.of()));
    // Calculate the cash-only fare
    fare.add(calculateFaresForType(USD, FareType.regular, legs, List.of()));
    return fare;
  }

  @Override
  public ItineraryFare calculateFaresForType(
    Currency currency,
    FareType fareType,
    List<Leg> legs,
    Collection<FareRuleSet> fareRules
  ) {
    if (isElectronicPayment(fareType)) {
      return calculateElectronicFares(currency, fareType, legs);
    } else {
      return calculateCashFares(currency, fareType, legs);
    }
  }

  private ItineraryFare calculateCashFares(
    Currency currency,
    FareType fareType,
    List<Leg> legs
  ) {
    Multimap<Leg, FareOffer> fareProductUses = LinkedHashMultimap.create();
    for (Leg leg : legs) {
      Money legFare = getBaseFare(classify(leg));
      if (legFare != null) {
        var product = FareProduct
          .of(new FeedScopedId(REGION_ID, fareType.name()), fareType.name(), legFare)
          .build();
        fareProductUses.put(leg, FareOffer.of(leg.startTime(), product));
      }
    }
    var fare = ItineraryFare.empty();
    fare.addFareProductUses(fareProductUses);
    return fare;
  }

  private ItineraryFare calculateElectronicFares(
    Currency currency,
    FareType fareType,
    List<Leg> legs
  ) {
    Multimap<Leg, FareOffer> fareProductUses = LinkedHashMultimap.create();

    FareOffer currentOffer = null;
    RideType lastRideType = null;
    Money lastFareWithTransfer = null;
    var transferWindowStart = legs.get(0).startTime();
    boolean inTransfer = false;

    for (Leg leg : legs) {
      RideType rideType = classify(leg);

      if (rideType == RideType.STREETCAR) {
        var product = FareProduct
          .of(
            new FeedScopedId(REGION_ID, fareType.name()),
            fareType.name(),
            STREETCAR_FARE
          )
          .build();
        fareProductUses.put(leg, FareOffer.of(leg.startTime(), product));
        continue;
      }

      if (rideType == RideType.OTHER) {
        continue;
      }

      boolean withinWindow = !leg.startTime().isAfter(
        transferWindowStart.plus(TRANSFER_WINDOW)
      );

      if (!inTransfer || !withinWindow) {
        // New transfer group — new offer at full base fare
        Money fare = getBaseFare(rideType);
        var product = FareProduct
          .of(new FeedScopedId(REGION_ID, fareType.name()), fareType.name(), fare)
          .build();
        currentOffer = FareOffer.of(leg.startTime(), product);
        lastFareWithTransfer = fare;
        lastRideType = rideType;
        transferWindowStart = leg.startTime();
        inTransfer = true;
      } else {
        Money transferFare = getTransferFare(lastRideType, rideType, lastFareWithTransfer);
        if (transferFare == null) {
          // No transfer available; start a new transfer group
          Money fare = getBaseFare(rideType);
          var product = FareProduct
            .of(new FeedScopedId(REGION_ID, fareType.name()), fareType.name(), fare)
            .build();
          currentOffer = FareOffer.of(leg.startTime(), product);
          lastFareWithTransfer = fare;
          transferWindowStart = leg.startTime();
        } else {
          // Otherwise, some sort of transfer is available, either free or upcharge
          var product = FareProduct
            .of(new FeedScopedId(REGION_ID, fareType.name()), fareType.name(), transferFare)
            .build();
          currentOffer = FareOffer.of(leg.startTime(), product);
          lastFareWithTransfer = getBaseFare(rideType);
        }
        // Free transfer: reuse currentOffer unchanged
        lastRideType = rideType;
      }

      fareProductUses.put(leg, currentOffer);
    }

    var fare = ItineraryFare.empty();
    fare.addFareProductUses(fareProductUses);
    return fare;
  }

  /**
   * Computes the transfer fare for a leg given 'from' and 'to' RideTypes. Also accepts a fare for
   * the previous leg; this is not currently used but could be in future.
   *
   * Returns null if no transfer is available (must pay full fare and start a new transfer group).
   * Returns ZERO_USD if the transfer is free.
   * Returns a positive amount for an upcharge.
   */
  @Nullable
  private Money getTransferFare(RideType fromRideType, RideType toRideType, Money lastFare) {

    if (fromRideType == RideType.MARTA) {
      return switch (toRideType) {
        // Free transfers within MARTA and to Cobb / Gwinnett / Xpress
        case MARTA, COBB, GWINNETT, XPRESS_BLUE, XPRESS_GREEN -> Money.ZERO_USD;
        // Streetcar handled separately above, OTHER has no transfer
        default -> null;
      };
    }

    // Transfering from CobbLinc
    if (fromRideType == RideType.COBB) {
      return switch (toRideType) {
        // Free transfers within Cobb and to MARTA
        case COBB, MARTA -> Money.ZERO_USD;
        // $1.50 upcharge to either Xpress zone
        case XPRESS_GREEN, XPRESS_BLUE -> Money.usDollars(1.50f);
        // No transfer otherwise
        default -> null;
      };
    }

    // Transfering from Ride Gwinnett
    if (fromRideType == RideType.GWINNETT) {
      return switch (toRideType) {
        // Free transfers within Gwinnett and to MARTA
        case GWINNETT, MARTA -> Money.ZERO_USD;
        // $1.00 upcharge to either Xpress zone
        case XPRESS_GREEN, XPRESS_BLUE -> Money.usDollars(1.00f);
        // No transfer otherwise
        default -> null;
      };
    }

    // Transfering from Xpress
    if (fromRideType == RideType.XPRESS_BLUE || fromRideType == RideType.XPRESS_GREEN) {
      return switch (toRideType) {
        // Free transfers within Xpress and to MARTA
        case XPRESS_BLUE, XPRESS_GREEN, MARTA -> Money.ZERO_USD;
        // No transfer otherwise
        default -> null;
      };
    }

    // Assume no transfer if none of the above apply
    return null;
  }

  @Nullable
  private Money getBaseFare(RideType rideType) {
    return switch (rideType) {
      case MARTA -> MARTA_FARE;
      case COBB -> COBB_FARE;
      case GWINNETT -> GWINNETT_FARE;
      case XPRESS_GREEN -> XPRESS_GREEN_FARE;
      case XPRESS_BLUE -> XPRESS_BLUE_FARE;
      case STREETCAR -> STREETCAR_FARE;
      case OTHER -> null;
    };
  }

  private static RideType classify(Leg leg) {
    String feedId = leg.route().getAgency().getId().getFeedId();
    String shortName = leg.route().getShortName();
    String shortNameLower = shortName != null ? shortName.toLowerCase() : "";

    return switch (feedId) {
      case MARTA_FEED_ID -> STREETCAR_SHORT_NAMES.contains(shortNameLower)
        ? RideType.STREETCAR
        : RideType.MARTA;
      case COBB_FEED_ID -> RideType.COBB;
      case GWINNETT_FEED_ID -> RideType.GWINNETT;
      case XPRESS_FEED_ID -> classifyXpress(leg, shortName);
      default -> RideType.OTHER;
    };
  }

  private static RideType classifyXpress(Leg leg, @Nullable String shortName) {
    if (shortName == null) {
      return RideType.OTHER;
    }

    // Route is entirely in Blue Zone
    if (XPRESS_BLUE_ROUTES.contains(shortName)) {
      return RideType.XPRESS_BLUE;
    }

    // Route in entirely in Green Zone
    if (XPRESS_GREEN_ROUTES.contains(shortName)) {
      return RideType.XPRESS_GREEN;
    }

    // Route is split between Green/Blue; consider specific stop IDs to determine zone
    if (XPRESS_SPLIT_ROUTES.contains(shortName)) {
      String fromStopId = leg.from().stop.getId().getId();
      String toStopId = leg.to().stop.getId().getId();

      if (
        SPLIT_ROUTE_BLUE_STOP_IDS.contains(fromStopId) ||
          SPLIT_ROUTE_BLUE_STOP_IDS.contains(toStopId)
      ) {
        return RideType.XPRESS_BLUE;
      }
      if (
        SPLIT_ROUTE_GREEN_STOP_IDS.contains(fromStopId) ||
          SPLIT_ROUTE_GREEN_STOP_IDS.contains(toStopId)
      ) {
        return RideType.XPRESS_GREEN;
      }
    }

    return RideType.OTHER;
  }

  private static boolean isElectronicPayment(FareType fareType) {
    return (
      fareType == FareType.electronicRegular ||
        fareType == FareType.electronicSenior ||
        fareType == FareType.electronicSpecial ||
        fareType == FareType.electronicYouth
    );
  }
}