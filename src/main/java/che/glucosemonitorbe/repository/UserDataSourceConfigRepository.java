package che.glucosemonitorbe.repository;

import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.domain.UserDataSourceConfig;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface UserDataSourceConfigRepository extends JpaRepository<UserDataSourceConfig, UUID> {

    /**
     * Find all configurations for a user by user ID
     */
    List<UserDataSourceConfig> findByUserIdOrderByCreatedAtDesc(UUID userId);

    /**
     * Find active configuration for a user by user ID and data source type
     */
    Optional<UserDataSourceConfig> findByUserIdAndDataSourceAndIsActiveTrue(UUID userId, UserDataSourceConfig.DataSourceType dataSource);

    /**
     * User IDs that have an active configuration of {@code dataSource} and are themselves active
     * ({@code users.is_active}) - the background sync membership. Inactive users are never polled.
     */
    @Query("SELECT DISTINCT c.user.id FROM UserDataSourceConfig c WHERE c.dataSource = :dataSource AND c.isActive = true"
            + " AND c.user.active = true")
    List<UUID> findDistinctUserIdsByDataSourceAndIsActiveTrue(@Param("dataSource") UserDataSourceConfig.DataSourceType dataSource);

    /**
     * User IDs with an active LibreLinkUp configuration that has email, password and a non-blank patientId
     * whose user is active ({@code users.is_active}) - the Libre due-queue membership. Inactive users
     * are never logged in to LibreLinkUp.
     */
    @Query("SELECT DISTINCT c.user.id FROM UserDataSourceConfig c WHERE c.dataSource = che.glucosemonitorbe.domain.UserDataSourceConfig.DataSourceType.LIBRE_LINK_UP"
            + " AND c.isActive = true AND c.user.active = true AND c.libreCredentialsRejectedAt IS NULL"
            + " AND c.libreEmail IS NOT NULL AND c.librePassword IS NOT NULL"
            + " AND c.librePatientId IS NOT NULL AND TRIM(c.librePatientId) <> ''")
    List<UUID> findActiveLibreUserIdsWithCredentials();

    /**
     * The same credentialed LibreLinkUp configurations whose user is inactive ({@code users.is_active}
     * false): the users the Libre lane does not poll, which the idle keep-alive syncs a few times a day
     * so their readings do not fall out of LibreLinkUp's 12 h graph before they come back.
     */
    @Query("SELECT DISTINCT c.user.id FROM UserDataSourceConfig c WHERE c.dataSource = che.glucosemonitorbe.domain.UserDataSourceConfig.DataSourceType.LIBRE_LINK_UP"
            + " AND c.isActive = true AND c.user.active = false AND c.libreCredentialsRejectedAt IS NULL"
            + " AND c.libreEmail IS NOT NULL AND c.librePassword IS NOT NULL"
            + " AND c.librePatientId IS NOT NULL AND TRIM(c.librePatientId) <> ''")
    List<UUID> findInactiveLibreUserIdsWithCredentials();

    /**
     * Deactivate all configurations of a specific type for a user
     */
    @Modifying
    @Transactional
    @Query("UPDATE UserDataSourceConfig c SET c.isActive = false WHERE c.user.id = :userId AND c.dataSource = :dataSource")
    void deactivateConfigsByUserIdAndDataSource(@Param("userId") UUID userId, @Param("dataSource") UserDataSourceConfig.DataSourceType dataSource);

    /**
     * Flags the user's active LibreLinkUp config as having credentials LibreLinkUp rejected; the
     * sync then leaves it alone until {@link #clearLibreCredentialsRejected} (credentials saved).
     */
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("UPDATE UserDataSourceConfig c SET c.libreCredentialsRejectedAt = :at WHERE c.user.id = :userId"
            + " AND c.dataSource = che.glucosemonitorbe.domain.UserDataSourceConfig.DataSourceType.LIBRE_LINK_UP"
            + " AND c.isActive = true AND c.libreCredentialsRejectedAt IS NULL")
    int markLibreCredentialsRejected(@Param("userId") UUID userId, @Param("at") java.time.Instant at);

    /** Clears the rejected-credentials flag on the user's LibreLinkUp configs. */
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("UPDATE UserDataSourceConfig c SET c.libreCredentialsRejectedAt = NULL WHERE c.user.id = :userId"
            + " AND c.dataSource = che.glucosemonitorbe.domain.UserDataSourceConfig.DataSourceType.LIBRE_LINK_UP"
            + " AND c.libreCredentialsRejectedAt IS NOT NULL")
    int clearLibreCredentialsRejected(@Param("userId") UUID userId);
}
