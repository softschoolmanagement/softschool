package com.softschool.backend.model;

import jakarta.persistence.*;
import lombok.Data;

/**
 * Settings > Website Management — the content of the school's public website.
 * One row per school (School.schoolId, e.g. "SS_77_12").
 *
 * The content is one JSON document, cleaned and size-checked by
 * SchoolWebsiteController before it is stored:
 *
 *   {
 *     "version": 1,
 *     "details":    { "aboutUs", "whyUs", "history", "foundedYear", "address",
 *                     "phones": [ { "id": 1, "number" } ], "founders": [ { "name", "role", "photo" } ],
 *                     "facilities": [ { "title", "image", "description" } ] },
 *     "faculty":    { "management": [ { "name", "title", "description", "photo" } ],
 *                     "teaching":   [ { "name", "title", "qualification", "description", "photo" } ] },
 *     "gallery":    [ { "type": "image", "image", "caption" } | { "type": "video", "video": link, "caption" } ],
 *     "news":       [ { "id", "title", "date", "body", "image" } ],
 *     "newsPopup":  { "enabled", "type": "text"|"image"|"video", "heading", "text", "image", "video": link },
 *     "components": { "hero": { "image", "headings": [ { "text", "level" } ], "paragraph" },
 *                     "slider": [ { "image" } ] }
 *   details also has "vision", "mission" and "pictures": { "aboutUs": [..2], "whyUs", "history",
 *   "vision", "mission" } — up to 2 picture file names per text section,
 *   "leaders": [ { "name", "designation", "message", "photo" } ] and
 *   "downloads": [ { "title", "description", "file": "{uuid}.pdf", "fileName", "size" } ].
 *   components also has "faqs": [ { "question", "answer" } ] and "achievements":
 *   [ { "title", "category", "year", "awardedBy", "recipient", "description", "image" } ] and
 *   "events": [ { "title" (required), "category", "date": "YYYY-MM-DD", "time": "HH:MM",
 *   "location", "description", "image", "status": "upcoming"|"completed", "keepUpcoming" } ].
 *   Picture and PDF files live in the same per-school folder.
 *   Every list item has "enabled" (false = hidden from the website, kept in Settings) and the
 *   list order is the display order. "visibility": { sectionKey: true|false } hides whole sections.
 *   }
 *
 * Pictures are NOT inside this JSON: they are real files on disk
 * (uploads/website/{schoolId}/{uuid}.{ext}, see FileStorageService) and the
 * JSON only holds their file names.
 *
 * Kept in its own table, not as a column of school_settings, so the large
 * website text is not sent with every GET /api/settings/{schoolId}.
 */
@Entity
@Data
@Table(name = "school_website",
       uniqueConstraints = @UniqueConstraint(columnNames = {"schoolId"}))
public class SchoolWebsite {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String schoolId;

    @Lob
    @Column(columnDefinition = "LONGTEXT")
    private String content;

    /** Epoch milliseconds of the last save. */
    private Long updatedAt;
}
