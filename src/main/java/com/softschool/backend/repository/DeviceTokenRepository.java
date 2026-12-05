package com.softschool.backend.repository;

import com.softschool.backend.model.DeviceToken;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface DeviceTokenRepository extends JpaRepository<DeviceToken, Long> {

    Optional<DeviceToken> findByToken(String token);

    /** Every device of one role in a school (e.g. all admin phones). */
    @Query("select d.token from DeviceToken d where d.schoolId = :schoolId and d.role = :role")
    List<String> tokensForRole(@Param("schoolId") String schoolId, @Param("role") String role);

    /** Every device of one role in a school, except one user (used so a teacher is not pinged by their own post). */
    @Query("select d.token from DeviceToken d where d.schoolId = :schoolId and d.role = :role and d.userKey <> :exceptKey")
    List<String> tokensForRoleExcept(@Param("schoolId") String schoolId, @Param("role") String role,
                                     @Param("exceptKey") String exceptKey);

    /** Devices of specific users (staffIds, or parent phone numbers). */
    @Query("select d.token from DeviceToken d where d.schoolId = :schoolId and d.role = :role and d.userKey in :keys")
    List<String> tokensForUsers(@Param("schoolId") String schoolId, @Param("role") String role,
                                @Param("keys") Collection<String> keys);

    /** Tokens Google says no longer exist (app uninstalled / data cleared). */
    @Transactional
    @Modifying
    @Query("delete from DeviceToken d where d.token in :tokens")
    int deleteByTokens(@Param("tokens") Collection<String> tokens);

    /** Phones that have not opened the app for a long time. */
    @Transactional
    @Modifying
    @Query("delete from DeviceToken d where d.lastSeenAt < :cutoff")
    int deleteStale(@Param("cutoff") Instant cutoff);
}
