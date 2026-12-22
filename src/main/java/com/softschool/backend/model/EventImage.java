package com.softschool.backend.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;

/**
 * The one event image shown to every user after the splash screen (see EventImageController).
 * There is at most one row, with id {@link #ONLY_ID}. The table is created automatically
 * (spring.jpa.hibernate.ddl-auto=update).
 */
@Entity
@Table(name = "event_image")
public class EventImage {

    public static final long ONLY_ID = 1L;

    @Id
    private Long id = ONLY_ID;

    /** Changes on every upload, so browsers and the app never show an old picture. */
    @Column(name = "image_version", nullable = false)
    private String imageVersion;

    @Column(name = "mime_type", nullable = false)
    private String mimeType;

    @Lob
    @Column(name = "image_data", nullable = false, columnDefinition = "LONGBLOB")
    private byte[] imageData;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getImageVersion() { return imageVersion; }
    public void setImageVersion(String imageVersion) { this.imageVersion = imageVersion; }
    public String getMimeType() { return mimeType; }
    public void setMimeType(String mimeType) { this.mimeType = mimeType; }
    public byte[] getImageData() { return imageData; }
    public void setImageData(byte[] imageData) { this.imageData = imageData; }
}
