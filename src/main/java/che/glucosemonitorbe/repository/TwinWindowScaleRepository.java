package che.glucosemonitorbe.repository;

import che.glucosemonitorbe.entity.TwinWindowScale;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Repository
public interface TwinWindowScaleRepository extends JpaRepository<TwinWindowScale, TwinWindowScale.Key> {

    List<TwinWindowScale> findByUserId(UUID userId);

    /** A bulk delete, so that it reaches the database before the rows that replace it. */
    @Modifying(flushAutomatically = true)
    @Transactional
    @Query("delete from TwinWindowScale s where s.userId = :userId")
    void deleteByUserId(@Param("userId") UUID userId);

    /** Swap all of the user's rows in one transaction. */
    @Transactional
    default void replace(UUID userId, List<TwinWindowScale> rows) {
        deleteByUserId(userId);
        saveAll(rows);
    }
}
