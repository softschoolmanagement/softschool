package com.softschool.backend.repository;

import com.softschool.backend.model.EventImage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface EventImageRepository extends JpaRepository<EventImage, Long> {

    /** Only the version text, so the status check never loads the picture itself. Empty when no image is set. */
    @Query("select e.imageVersion from EventImage e")
    List<String> findVersions();
}
