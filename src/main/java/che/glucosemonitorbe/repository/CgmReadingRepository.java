package che.glucosemonitorbe.repository;

import che.glucosemonitorbe.domain.CgmReading;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence access for {@link CgmReading} - the shared CGM cache for all supported
 * data sources (Nightscout, LibreLinkUp). Replaces the legacy
 * {@code NightscoutChartDataRepository}.
 */
@Repository
public interface CgmReadingRepository extends JpaRepository<CgmReading, UUID> {

    void deleteByUserId(UUID userId);

    long countByUserId(UUID userId);

    /**
     * Deletes every user's readings taken before {@code cutoffEpochMs}, by the reading's own time
     * ({@code date_timestamp}), not by when the row was written: a backfilled old reading ages out
     * with the rest. Rows with no reading time are kept.
     */
    @Modifying
    @Query("DELETE FROM CgmReading n WHERE n.dateTimestamp < :cutoffEpochMs")
    int deleteTakenBefore(@Param("cutoffEpochMs") long cutoffEpochMs);

    List<CgmReading> findByUserIdOrderByDateTimestampAsc(UUID userId);

    /** The newest readings first, one page of them: the latest {@code n} without reading the rest. */
    List<CgmReading> findByUserIdOrderByDateTimestampDesc(UUID userId, Pageable pageable);

    /** As above, only readings whose external id starts with {@code prefix} (e.g. {@code llu-}). */
    List<CgmReading> findByUserIdAndExternalIdStartingWithOrderByDateTimestampDesc(
            UUID userId, String prefix, Pageable pageable);

    /** The user's most recent stored reading, from any data source. */
    Optional<CgmReading> findFirstByUserIdOrderByDateTimestampDesc(UUID userId);

    Optional<CgmReading> findFirstByUserIdAndDataSourceOrderByDateTimestampDesc(UUID userId, CgmReading.DataSource dataSource);

    /** Paginated overload to avoid loading the whole CGM history into memory. */
    Page<CgmReading> findByUserIdOrderByDateTimestampAsc(UUID userId, Pageable pageable);

    /** Incremental fetch: readings strictly newer than the given epoch-ms timestamp. */
    List<CgmReading> findByUserIdAndDateTimestampGreaterThanOrderByDateTimestampAsc(
            UUID userId, Long dateTimestamp);

    /**
     * Readings whose epoch-ms timestamp falls within {@code [startTimestamp, endTimestamp]}, oldest
     * first. Used to locate the CGM reading nearest a target time (e.g. a baseline or +2h point)
     * via a small indexed window rather than scanning the user's whole history.
     */
    List<CgmReading> findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(
            UUID userId, Long startTimestamp, Long endTimestamp);

    /**
     * Single-round-trip existence check for a batch of upstream ids, scoped to one user
     * and one source. Replaces N individual SELECTs in the storage pipeline.
     */
    @Query("SELECT n.externalId FROM CgmReading n "
            + "WHERE n.userId = :userId AND n.dataSource = :dataSource AND n.externalId IN :ids")
    List<String> findExistingExternalIds(@Param("userId") UUID userId,
                                         @Param("dataSource") CgmReading.DataSource dataSource,
                                         @Param("ids") List<String> ids);

    /**
     * Single-round-trip existence check for a batch of reading timestamps (used when
     * entries lack an upstream id).
     */
    @Query("SELECT n.dateTimestamp FROM CgmReading n "
            + "WHERE n.userId = :userId AND n.dataSource = :dataSource AND n.dateTimestamp IN :timestamps")
    List<Long> findExistingDateTimestamps(@Param("userId") UUID userId,
                                          @Param("dataSource") CgmReading.DataSource dataSource,
                                          @Param("timestamps") List<Long> timestamps);

    /**
     * Patches trend and direction on an already-stored reading only when the stored trend is 0 or
     * null (i.e. the entry was written from a graph point that had no TrendArrow). Used to back-fill
     * the correct trend from the live glucoseMeasurement on the next LLU sync.
     */
    @Modifying
    @Query("UPDATE CgmReading r SET r.trend = :trend, r.direction = :direction " +
           "WHERE r.userId = :userId AND r.dataSource = :dataSource AND r.externalId = :externalId " +
           "AND (r.trend IS NULL OR r.trend = 0)")
    int updateTrendIfZero(@Param("userId") UUID userId,
                          @Param("dataSource") CgmReading.DataSource dataSource,
                          @Param("externalId") String externalId,
                          @Param("trend") Integer trend,
                          @Param("direction") String direction);
}
