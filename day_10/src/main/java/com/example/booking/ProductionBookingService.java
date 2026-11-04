package com.example.booking;

import com.example.booking.cache.Cache;
import com.example.booking.database.Database;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

@Service
public class ProductionBookingService {

    private static final Logger log = LoggerFactory.getLogger(ProductionBookingService.class);

    private final ConcurrentHashMap<String, CompletableFuture<SeatAvailability>> inFlightRequests =
            new ConcurrentHashMap<>();

    private final Cache cache;
    private final Database database;
    private final ExecutorService executor;
    private final MeterRegistry metrics;

    public ProductionBookingService(Cache cache, Database database,
                                    ExecutorService executor, MeterRegistry metrics) {
        this.cache = cache;
        this.database = database;
        this.executor = executor;
        this.metrics = metrics;
        Gauge.builder("availability.inflight", inFlightRequests, map -> map.size())
                .register(metrics);
    }

    public CompletableFuture<SeatAvailability> checkAvailability(String showId, String seatType) {
        String cacheKey = buildCacheKey(showId, seatType);

        SeatAvailability cached = cache.get(cacheKey);
        if (cached != null) {
            metrics.counter("availability.cache.hit").increment();
            return CompletableFuture.completedFuture(cached);
        }

        metrics.counter("availability.cache.miss").increment();

        return inFlightRequests
                .computeIfAbsent(cacheKey, key -> createDatabaseFuture(showId, seatType, key))
                .orTimeout(5, TimeUnit.SECONDS)
                .exceptionally(ex -> handleFailure(ex, showId, seatType));
    }

    private CompletableFuture<SeatAvailability> createDatabaseFuture(
            String showId, String seatType, String cacheKey) {

        metrics.counter("availability.coalesced.leader").increment();

        return CompletableFuture.supplyAsync(() -> {
            try {
                SeatAvailability availability = database.checkSeatAvailability(showId, seatType);

                int jitteredTtl = 5 + ThreadLocalRandom.current().nextInt(3);
                cache.put(cacheKey, availability, jitteredTtl);

                return availability;
            } finally {
                inFlightRequests.remove(cacheKey);
            }
        }, executor);
    }

    private SeatAvailability handleFailure(Throwable ex, String showId, String seatType) {
        metrics.counter("availability.error").increment();
        log.error("Failed to check availability for {}/{}", showId, seatType, ex);
        return SeatAvailability.unknown();
    }

    private String buildCacheKey(String showId, String seatType) {
        return "availability:" + showId + ":" + seatType;
    }




    public CompletableFuture<SeatAvailability> checkAvailability(
            String showId, String seatType) {

        // ============================================================
        // STEP 1: GENERATE CACHE KEY
        // ============================================================

        String key = "availability:" + showId + ":" + seatType;

        // All 100 requests generate the SAME key:
        //
        // availability:show-123:REGULAR
        //
        // ConcurrentHashMap will use this key to identify
        // requests that can share the same database operation.


        // ============================================================
        // STEP 2: CHECK CACHE (FAST PATH)
        // ============================================================

        SeatAvailability cached = cache.get(key);

        // REQUEST STATUS:
        //
        // R1   -> CACHE MISS
        // R2   -> CACHE MISS
        // R3   -> CACHE MISS
        // ...
        // R100 -> CACHE MISS
        //
        // Cache state:
        // availability:show-123:REGULAR -> NOT FOUND
        //
        // All 100 requests continue because the cache is empty.

        if (cached != null) {

            // If cache contains the result:
            //
            // Return an already-completed CompletableFuture.
            // No database call.
            // No ConcurrentHashMap lookup required.

            return CompletableFuture.completedFuture(cached);
        }


        // ============================================================
        // STEP 3: CREATE A NEW EMPTY FUTURE
        // ============================================================

        CompletableFuture<SeatAvailability> newFuture =
                new CompletableFuture<>();

        // REQUEST STATUS:
        //
        // Each request creates its own local future initially.
        //
        // R1   -> Future-1
        // R2   -> Future-2
        // R3   -> Future-3
        // ...
        // R100 -> Future-100
        //
        // IMPORTANT:
        // These futures are NOT yet stored in the HashMap.
        // They are only local objects.


        // ============================================================
        // STEP 4: TRY TO REGISTER FUTURE IN CONCURRENT HASHMAP
        // ============================================================

        CompletableFuture<SeatAvailability> existing =
                inFlightRequests.putIfAbsent(key, newFuture);

        // THIS IS THE MOST IMPORTANT STEP.
        //
        // putIfAbsent() is an atomic operation.
        //
        // Only ONE request can insert a future for this key.
        //
        // Suppose R1 wins:
        //
        // R1:
        //   existing = null
        //   newFuture gets inserted into ConcurrentHashMap.
        //
        // R2:
        //   existing = Future-1
        //   Future-2 is NOT inserted.
        //
        // R3:
        //   existing = Future-1
        //   Future-3 is NOT inserted.
        //
        // ...
        //
        // R100:
        //   existing = Future-1
        //   Future-100 is NOT inserted.
        //
        // CONCURRENT HASHMAP STATE:
        //
        // {
        //   "availability:show-123:REGULAR" : Future-1
        // }
        //
        // 1 future stored.
        // 99 local futures discarded after this method returns.
        // 100 requests share Future-1.


        // ============================================================
        // STEP 5: CHECK WHETHER ANOTHER REQUEST IS THE LEADER
        // ============================================================

        if (existing != null) {

            // FOLLOWER REQUESTS: R2 TO R100
            //
            // Another request has already registered its future.
            //
            // DO NOT call the database.
            // DO NOT create another database task.
            //
            // Return the existing shared future.
            //
            // These 99 requests wait asynchronously for Future-1.
            //
            // The exceptionally() stage provides a fallback
            // if the shared future completes exceptionally.

            return existing.exceptionally(
                    ex -> handleFailure(ex, showId, seatType)
            );
        }

        // LEADER REQUEST: R1 ONLY
        //
        // existing == null
        //
        // R1 successfully inserted Future-1.
        //
        // R1 becomes responsible for starting the database operation.


        // ============================================================
        // STEP 6: INCREMENT LEADER METRIC
        // ============================================================

        metrics.counter("availability.coalesced.leader").increment();

        // Metric:
        //
        // availability.coalesced.leader = 1
        //
        // Only the leader increments this counter.
        // Followers do not increment it.


        try {

            // ========================================================
            // STEP 7: SUBMIT DATABASE TASK TO EXECUTOR
            // ========================================================

            CompletableFuture.supplyAsync(() -> {

                        // This code executes on a thread from executor.
                        // It does NOT execute on the incoming request thread.

                        // Example:
                        // Incoming request thread -> R1
                        // Database execution thread -> T1


                        // ====================================================
                        // STEP 8: EXECUTE DATABASE QUERY
                        // ====================================================

                        SeatAvailability result =
                                database.checkSeatAvailability(showId, seatType);

                        // DATABASE STATUS:
                        //
                        // R1  -> Database call executing.
                        // R2-R100 -> Sharing Future-1.
                        //
                        // Only ONE database query is executing.
                        //
                        // Suppose database returns:
                        //
                        // SeatAvailability:
                        //   availableSeats = 50
                        //   status = AVAILABLE


                        // ====================================================
                        // STEP 9: UPDATE CACHE
                        // ====================================================

                        int ttl =
                                5 + ThreadLocalRandom.current().nextInt(3);

                        cache.put(key, result, ttl);

                        // CACHE STATUS:
                        //
                        // availability:show-123:REGULAR
                        //   -> SeatAvailability(50 available)
                        //   -> TTL = 5, 6, or 7 seconds
                        //
                        // Now a NEW request can directly read from cache.
                        //
                        // Existing 100 requests are still sharing Future-1.

                        return result;

                    }, executor)

                    // ========================================================
                    // STEP 10: APPLY DATABASE FUTURE TIMEOUT
                    // ========================================================

                    .orTimeout(5, TimeUnit.SECONDS)

                    // If the future does not complete within 5 seconds:
                    //
                    // Future-1 completes exceptionally with TimeoutException.
                    //
                    // IMPORTANT:
                    // This does NOT automatically cancel the database query.
                    // The database operation may continue running.


                    // ========================================================
                    // STEP 11: HANDLE FUTURE COMPLETION
                    // ========================================================

                    .whenComplete((result, error) -> {

                        try {

                            if (error != null) {

                                // FAILURE SCENARIO:
                                //
                                // Database failure OR timeout.
                                //
                                // Complete shared Future-1 exceptionally.
                                //
                                // All followers will observe the same failure.

                                newFuture.completeExceptionally(error);

                            } else {

                                // SUCCESS SCENARIO:
                                //
                                // Database returned successfully.
                                //
                                // Complete shared Future-1 with result.
                                //
                                // R1-R100 can now receive:
                                //
                                // SeatAvailability(50 available)

                                newFuture.complete(result);
                            }

                        } finally {

                            // =================================================
                            // STEP 12: REMOVE IN-FLIGHT FUTURE
                            // =================================================

                            inFlightRequests.remove(key, newFuture);

                            // HASHMAP STATUS:
                            //
                            // BEFORE:
                            // {
                            //   "availability:show-123:REGULAR" : Future-1
                            // }
                            //
                            // AFTER:
                            // {}
                            //
                            // Future-1 is removed.
                            //
                            // A new request can now create another
                            // database operation if the cache misses.

                        }
                    });

        } catch (Exception ex) {

            // ========================================================
            // STEP 13: HANDLE SYNCHRONOUS SUBMISSION FAILURE
            // ========================================================

            // Example:
            // Executor rejects the task because its queue is full.

            newFuture.completeExceptionally(ex);

            // Remove only our own mapping.

            inFlightRequests.remove(key, newFuture);
        }


        // ============================================================
        // STEP 14: RETURN RESULT TO LEADER
        // ============================================================

        return newFuture.exceptionally(
                ex -> handleFailure(ex, showId, seatType)
        );

        // R1 also receives the fallback response if the operation fails.
        //
        // SUCCESS:
        //   SeatAvailability(50 available)
        //
        // FAILURE:
        //   SeatAvailability.unknown()
    }

}
