package com.softschool.backend.controller;

import com.softschool.backend.model.Student;
import com.softschool.backend.repository.StudentRepository;
import com.softschool.backend.service.FileStorageService;
import com.softschool.backend.service.PlanEnforcementService;
import com.softschool.backend.service.StudentCacheService;
import com.softschool.backend.service.StudentCacheService.CachedFile;
import com.softschool.backend.service.StudentCacheService.Kind;
import java.io.UncheckedIOException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;

@RestController
@RequestMapping("/api/students")
public class StudentController {

    @Autowired
    private StudentRepository studentRepository;

    @Autowired
    private PlanEnforcementService planEnforcementService;

    @Autowired
    private FileStorageService fileStorageService;

    // Server-side cache of the finished /students, /list, /sync and /summary
    // JSON and of decoded photo / B-Form bytes. It is cleared automatically
    // on every Student insert/update/delete (StudentCacheInvalidationListener),
    // so the write paths in this controller do not need to touch it.
    @Autowired
    private StudentCacheService studentCache;

    @Autowired
    private com.softschool.backend.security.SchoolSessionService schoolSessionService;

    @Autowired
    private com.softschool.backend.service.SiblingLinkService siblingLinkService;

    private static final org.slf4j.Logger siblingLog =
            org.slf4j.LoggerFactory.getLogger(StudentController.class);

    @PostMapping({"", "/"})
    public ResponseEntity<?> saveStudent(@RequestBody(required = false) Student incoming) {
        if (incoming == null) {
            return badRequest("Request body is required.");
        }
        return persistStudent(incoming);
    }

    /**
     * REST-compatible update alias. The page currently uses POST for both
     * create and edit, but this route makes edits work for clients that use
     * PUT /api/students/{regNo}?schoolId=....
     */
    @PutMapping("/{regNo}")
    public ResponseEntity<?> updateStudent(
            @PathVariable String regNo,
            @RequestParam(required = false) String schoolId,
            @RequestBody(required = false) Student incoming) {
        if (incoming == null) {
            return badRequest("Request body is required.");
        }
        if (isBlank(incoming.getRegNo())) {
            incoming.setRegNo(regNo);
        }
        if (isBlank(incoming.getSchoolId()) && !isBlank(schoolId)) {
            incoming.setSchoolId(schoolId);
        }
        return persistStudent(incoming);
    }

    private ResponseEntity<?> persistStudent(Student incoming) {
        if (isBlank(incoming.getSchoolId())) {
            return badRequest("schoolId is required.");
        }
        if (incoming.getCustomFields() != null && !isValidCustomFields(incoming.getCustomFields())) {
            return badRequest("customFields must be a JSON object of custom_* text values.");
        }

        // FIX: for an update, load the ROW THAT ALREADY EXISTS in MySQL and
        // copy the incoming fields onto it, instead of saving the raw request
        // body as a brand-new entity. Saving the request body directly wiped
        // out any column the frontend didn't happen to send in that request
        // (this is what was silently deleting student.photo on every edit).
        Student toSave;
        // Set when an edit changes any sibling-detection field — triggers the
        // automatic sibling match below (SiblingLinkService).
        boolean fatherDetailsChanged = false;
        // Sibling group the student belonged to BEFORE this edit (the edit overwrites it).
        String oldSiblingGroupId = null;
        if (incoming.getRegNo() != null) {
            Student existing = studentRepository
                    .findByRegNoAndSchoolId(incoming.getRegNo(), incoming.getSchoolId())
                    .orElse(null);

            if (existing != null && Boolean.TRUE.equals(incoming.getNewAdmission())) {
                // A new admission with a hand-typed registration number that is
                // already taken: refuse it rather than overwrite the other student.
                return ResponseEntity.status(HttpStatus.CONFLICT).body(errorBody(
                        "Registration number " + incoming.getRegNo()
                        + " is already used by another student. Enter a different one."));
            }
            if (existing != null) {
                // Editing an existing student doesn't change headcount, so
                // only the feature lock applies here — not the seat limit.
                planEnforcementService.requireFeature(incoming.getSchoolId(), PlanEnforcementService.FEATURE_STUDENTS);
                toSave = existing;                     // the managed row already in the DB
                oldSiblingGroupId = existing.getSiblingGroupId();
                // The school's "How to detect siblings" fields (default: father name + CNIC).
                java.util.List<String> matchFields = siblingLinkService.matchFieldsForSchool(incoming.getSchoolId());
                java.util.List<String> oldMatch =
                        com.softschool.backend.service.SiblingLinkService.matchValues(existing, matchFields);
                copyUpdatableFields(incoming, toSave);  // overlay only the fields the form sent
                fatherDetailsChanged = !oldMatch.equals(
                        com.softschool.backend.service.SiblingLinkService.matchValues(toSave, matchFields));
            } else {
                // Genuinely new student: enforce both the "students" feature
                // lock and the plan's studentLimit (Security Audit #2 — this
                // was previously only checked in the browser).
                planEnforcementService.requireCapacityForNewStudent(incoming.getSchoolId());
                toSave = incoming;
            }
        } else {
            planEnforcementService.requireCapacityForNewStudent(incoming.getSchoolId());
            toSave = incoming;
        }

        if (toSave.getStatus() == null) {
            toSave.setStatus("active");
        }

        Student saved = studentRepository.save(toSave);

        // A sibling-detection field just changed: if another active student of
        // this school matches on all of the school's chosen fields, link them.
        // A failure here must never fail the student save itself.
        if (fatherDetailsChanged) {
            try {
                // 1) Father details changed and no longer match the family -> leave the sibling group.
                if (oldSiblingGroupId != null && !oldSiblingGroupId.trim().isEmpty()) {
                    Student unlinked = siblingLinkService.unlinkIfFatherChanged(saved.getId(), oldSiblingGroupId);
                    if (unlinked != null) saved = unlinked;
                }
                // 2) ...then join another family if the new father details match one.
                Student linked = siblingLinkService.linkByFatherDetails(saved.getId());
                if (linked != null) saved = linked;
            } catch (Exception e) {
                siblingLog.warn("Auto sibling link failed for student {}: {}", saved.getRegNo(), e.toString());
            }
        }
        return ResponseEntity.ok(saved);
    }

    /**
     * Copy every field from the incoming request onto the existing managed
     * entity, EXCEPT: never overwrite photo/certData with a blank value.
     * That's the actual safety net — if a future request from the frontend
     * ever forgets to include the photo, the previously saved photo survives
     * instead of being nulled out.
     */
    private void copyUpdatableFields(Student in, Student existing) {
        existing.setFullName(in.getFullName());
        existing.setRollNo(in.getRollNo());
        existing.setStudentClass(in.getStudentClass());
        existing.setSection(in.getSection());
        existing.setAdmissionDate(in.getAdmissionDate());
        existing.setGender(in.getGender());
        existing.setDob(in.getDob());
        existing.setAge(in.getAge());
        existing.setStudentBform(in.getStudentBform());
        existing.setMedicalIssues(in.getMedicalIssues());
        existing.setOrphanStatus(in.getOrphanStatus());
        existing.setPreviousSchool(in.getPreviousSchool());
        existing.setPreviousClass(in.getPreviousClass());
        // Admission Class is set once (when the student is admitted) and never
        // changes on promotion — only overwrite it with a real value, so an
        // older client that doesn't send the field can't wipe it.
        if (in.getAdmissionClass() != null && !in.getAdmissionClass().trim().isEmpty()) {
            existing.setAdmissionClass(in.getAdmissionClass());
        }
        existing.setGuardianName(in.getGuardianName());
        existing.setGuardianRole(in.getGuardianRole());
        existing.setGuardianCnic(in.getGuardianCnic());
        // Father details: only overwrite when the request actually carries the
        // field (null = "not sent"). Full-object PUTs from other pages (e.g. the
        // finance cache) may predate these fields and must not wipe them; the
        // admission/edit form always sends a string (possibly "") so clearing works.
        if (in.getFatherFullName() != null) existing.setFatherFullName(in.getFatherFullName());
        if (in.getFatherCnic() != null)     existing.setFatherCnic(in.getFatherCnic());
        existing.setPhone1(in.getPhone1());
        existing.setPhone2(in.getPhone2());
        existing.setPermanentAddress(in.getPermanentAddress());
        existing.setMailingAddress(in.getMailingAddress());
        existing.setStandardFee(in.getStandardFee());
        existing.setAdmissionFee(in.getAdmissionFee());
        existing.setTuitionDiscount(in.getTuitionDiscount());
        existing.setTransportDiscount(in.getTransportDiscount());
        existing.setSiblingDiscount(in.getSiblingDiscount());
        existing.setTransportMode(in.getTransportMode());
        existing.setTransportType(in.getTransportType());
        existing.setTransportFee(in.getTransportFee());
        existing.setNetPayable(in.getNetPayable());
        existing.setOtherFeesData(in.getOtherFeesData());
        existing.setIsLifetime(in.getIsLifetime());
        existing.setDiscountExpiry(in.getDiscountExpiry());
        if (in.getStatus() != null) {
            existing.setStatus(in.getStatus());
        }

        // Graduation snapshot (see Student.graduatedDate for why this needs
        // to be copied explicitly, same reasoning as droppedDate below).
        existing.setGraduatedDate(in.getGraduatedDate());
        existing.setGraduatedYear(in.getGraduatedYear());
        existing.setGraduatedClass(in.getGraduatedClass());
        existing.setGraduatedSection(in.getGraduatedSection());

        // Sibling link fields — without copying these here, marking the
        // ORIGINAL (already-admitted) student as part of a sibling group
        // silently failed to persist: the entity gained the columns, but an
        // update to an existing student only ever passed through this
        // whitelist, which never listed them.
        existing.setSiblingGroupId(in.getSiblingGroupId());
        existing.setIsSibling(in.getIsSibling());
        existing.setSiblingOf(in.getSiblingOf());
        existing.setHasSiblings(in.getHasSiblings());

        // Archive Center "Date Removed" — see Student.droppedDate for why
        // this needs to be copied explicitly, same reasoning as the sibling
        // fields above.
        existing.setDroppedDate(in.getDroppedDate());

        // Voucher / arrears state (manage-finance.js) — see Student.arrears
        // for why these need to be copied explicitly, same reasoning as the
        // sibling/droppedDate fields above: adding the columns alone does
        // nothing unless an update actually overlays them onto the managed
        // row here.
        existing.setArrears(in.getArrears());
        existing.setVoucherCustomFees(in.getVoucherCustomFees());
        existing.setVoucherCustomFeesMonth(in.getVoucherCustomFeesMonth());
        existing.setVoucherBulkDiscount(in.getVoucherBulkDiscount());
        existing.setVoucherNote(in.getVoucherNote());

        // Custom admission fields (Settings -> Admission Management). Only overwrite when the
        // request carries them: bulk PUTs from other pages (finance cache) predate this field
        // and must not wipe it. The admission/edit form always sends the full object.
        if (in.getCustomFields() != null) existing.setCustomFields(in.getCustomFields());

        // Guarded fields: only overwrite if the incoming value is non-blank,
        // so a save that (for whatever reason) arrives without a photo/certData
        // never erases the one already on file.
        //
        // When the incoming value is a NEW managed file path (i.e. the user
        // actually uploaded a replacement via /files/photo or /files/bform —
        // see below) and it differs from what's already stored, the old file
        // on disk is now orphaned, so it's deleted here. This never touches
        // legacy inline base64 values (isManagedPath() only recognises our
        // own "photos/…" / "bforms/…" paths).
        if (!isBlank(in.getPhoto()) && isAcceptableStoredFileValue(in.getPhoto())) {
            String oldPhoto = existing.getPhoto();
            if (fileStorageService.isManagedPath(oldPhoto) && !in.getPhoto().equals(oldPhoto)) {
                fileStorageService.deleteQuietly(oldPhoto);
            }
            existing.setPhoto(in.getPhoto());
        }
        if (!isBlank(in.getCertData()) && isAcceptableStoredFileValue(in.getCertData())) {
            String oldCert = existing.getCertData();
            if (fileStorageService.isManagedPath(oldCert) && !in.getCertData().equals(oldCert)) {
                fileStorageService.deleteQuietly(oldCert);
            }
            existing.setCertData(in.getCertData());
        }
    }

    /**
     * DEFENSE IN DEPTH — the blank check above was the only guard on
     * in.getPhoto()/in.getCertData(), but "non-blank" is not the same as
     * "a real thing to store". The frontend's roster cache turns a stored
     * managed path into a resolved http(s) DISPLAY URL for <img src> (see
     * manage-students.js studentPhotoUrl()); if any code path on that side
     * ever sends that resolved URL back on an update instead of the raw
     * path (or nothing), this previously accepted it as gospel — deleting
     * the real file on disk (path mismatch against what's actually stored)
     * and overwriting the DB column with the URL text itself, which then
     * 404s forever since it's neither a managed path nor valid base64.
     * That client-side bug is now fixed too, but this backend guard makes
     * the same class of mistake harmless no matter where it originates
     * (a different client, a future regression, a stray script, etc.).
     *
     * Acceptable values: our own managed relative path ("photos/…",
     * "bforms/…"), or a legacy inline value (bare base64 or a
     * "data:...;base64,…" URI). Anything that looks like a browsable URL
     * (http:// or https://) is rejected — that is a DISPLAY artifact, never
     * something that should be persisted as the stored value.
     */
    private boolean isAcceptableStoredFileValue(String value) {
        String v = value.trim();
        if (v.startsWith("http://") || v.startsWith("https://")) {
            return false;
        }
        return true;
    }

    /**
     * BUGFIX — "arrears/voucher edits never persist": manage-finance.js's
     * saveStudentsCache() has always PUT-ed the whole roster to this exact
     * URL ({@code PUT /api/students} with body {@code {items:[...],
     * schoolId}}) every time it edits arrears, a voucher note, or a custom
     * voucher breakdown. No handler existed for it — only POST "" (create
     * one) and PUT "/{regNo}" (update one) did — so every one of those
     * saves 404'd silently (_backendSave only console.warns on a failed
     * request) and never reached the database at all.
     *
     * Upserts each item through the same existing-row-merge logic as the
     * single-student endpoints above (never a delete-then-recreate of the
     * whole table, which would be destructive for roster data and would
     * mint new IDs). Unknown/malformed items are skipped rather than
     * failing the whole batch, matching FinanceController#bulkSave's
     * tolerance.
     */
    @PutMapping({"", "/"})
    public ResponseEntity<?> bulkSaveStudents(@RequestBody(required = false) Map<String, Object> payload) {
        if (payload == null) return badRequest("Request body is required.");
        String schoolId = payload.get("schoolId") != null ? payload.get("schoolId").toString() : null;
        if (isBlank(schoolId)) return badRequest("schoolId is required.");

        Object itemsObj = payload.get("items");
        if (!(itemsObj instanceof java.util.List)) return badRequest("items array is required.");

        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        int saved = 0;
        for (Object item : (java.util.List<?>) itemsObj) {
            try {
                Student incoming = mapper.convertValue(item, Student.class);
                if (isBlank(incoming.getSchoolId())) incoming.setSchoolId(schoolId);
                if (isBlank(incoming.getSchoolId())) continue; // still no schoolId — skip rather than fail the batch
                persistStudent(incoming);
                saved++;
            } catch (Exception e) {
                // Skip a single malformed item rather than failing the whole batch —
                // matches FinanceController#bulkSave's per-item tolerance.
            }
        }

        // PERFORMANCE FIX — this used to end with
        //     return ResponseEntity.ok(studentRepository.findBySchoolId(schoolId));
        // which re-read and re-serialised EVERY student in the school,
        // base64 photos included, and shipped it all back to a browser that
        // throws the response away (manage-finance.js's _backendSave ignores
        // the body on success). On a roster with photos that is tens of
        // megabytes of pure waste on every single fee edit. Returning a small
        // acknowledgement instead costs nothing and changes no behaviour.
        return ResponseEntity.ok(Collections.singletonMap("saved", saved));
    }

    /**
     * SERVER CACHE — this is the heaviest read in the app (every column of
     * every student, photo/certData LONGTEXT included) and Manage Students
     * calls it once per page load to backfill photos/B-Forms. The finished,
     * gzipped JSON is now kept in memory per school and rebuilt only after a
     * student row actually changes (see StudentCacheService).
     */
    @GetMapping
    public ResponseEntity<?> getAllStudents(
            @RequestParam(required = false) String schoolId,
            @RequestHeader(value = "Accept-Encoding", required = false) String acceptEncoding) {
        if (isBlank(schoolId)) {
            return badRequest("schoolId query parameter is required.");
        }
        return studentCache.toResponse(
                studentCache.getJson(Kind.FULL, schoolId, () -> studentRepository.findBySchoolId(schoolId)),
                acceptEncoding);
    }

    /**
     * PERFORMANCE FIX — both the main dashboard's Student attendance card
     * (main.js's calculateFinancials -> loadAttendanceData) and the
     * Attendance page's student roster cards (attendance.js's
     * loadRealStudents()) used to call plain GET /api/students, which
     * drags every student's base64 photo/certData/otherFeesData LONGTEXT
     * blob along with it (Hibernate fetches @Lob string columns eagerly
     * here) even though neither caller ever reads those fields — main.js
     * only needs regNo/status/admissionDate/admissionFee, and
     * attendance.js only needs regNo/fullName/studentClass/section/
     * guardianName/status. For a school with a few hundred students with
     * photos on file, that's megabytes of JSON parsed and thrown away on
     * every single dashboard/attendance-page load.
     *
     * This lightweight endpoint (see StudentSummaryDTO / the JPQL
     * projection in StudentRepository) selects only those columns at the
     * SQL level, so the LOB columns never get read off disk or sent over
     * the wire for this call. Full student records (with photos) are still
     * served as before by GET /api/students, for Manage Students.
     */
    @GetMapping("/summary")
    public ResponseEntity<?> getStudentsSummary(
            @RequestParam(required = false) String schoolId,
            @RequestHeader(value = "Accept-Encoding", required = false) String acceptEncoding) {
        if (isBlank(schoolId)) {
            return badRequest("schoolId query parameter is required.");
        }
        return studentCache.toResponse(
                studentCache.getJson(Kind.SUMMARY, schoolId, () -> studentRepository.findSummaryBySchoolId(schoolId)),
                acceptEncoding);
    }

    /**
     * PERFORMANCE FIX / BUGFIX — the frontend (manage-students.js's
     * syncWithBackend() and manage-finance.js's refreshStudentsCache())
     * has always called GET /api/students/sync on every background poll,
     * but this endpoint did not exist. The request therefore fell through
     * to GET /{regNo} below with regNo = "sync", matched no student, and
     * returned 404 on EVERY poll — so live sync silently never worked on
     * either page: Manage Students showed its indicator as "offline" and
     * Manage Finance's _backendGet returned null, which its
     * `if (!Array.isArray(data)) return;` guard swallowed without a word.
     *
     * StudentSyncDTO and StudentRepository#findSyncBySchoolId already
     * existed for exactly this route; only the controller method was
     * missing. Returns every field either page's poll loop reads EXCEPT
     * photo/certData/hasSiblings, so a routine 6-10 second poll never
     * re-reads those LONGTEXT blobs off disk or back over the wire.
     */
    @GetMapping("/sync")
    public ResponseEntity<?> getStudentsSync(
            @RequestParam(required = false) String schoolId,
            @RequestHeader(value = "Accept-Encoding", required = false) String acceptEncoding) {
        if (isBlank(schoolId)) {
            return badRequest("schoolId query parameter is required.");
        }
        // SERVER CACHE — this is the 6-10 second background poll, so on an
        // idle roster nearly every call is now answered from memory.
        return studentCache.toResponse(
                studentCache.getJson(Kind.SYNC, schoolId, () -> studentRepository.findSyncBySchoolId(schoolId)),
                acceptEncoding);
    }

    /**
     * PERFORMANCE FIX (Manage Students' 1-2 minute first load) — the full
     * GET /api/students above returns complete Student entities, including
     * the photo and certData LONGTEXT columns. Those hold base64 images,
     * which are ~133% the size of the original file, so a 300-student
     * school with photos on file is tens of megabytes of JSON read off
     * disk, serialized, shipped Europe -> Asia, and parsed by the browser
     * before a single row can render.
     *
     * This endpoint returns every field Manage Students actually needs to
     * render its table, profile card and edit form — i.e. everything
     * except photo and certData — plus a `hasPhoto` flag. The page then
     * loads each photo lazily, one <img> at a time, from
     * GET /{regNo}/photo below, which the browser can cache and fetch in
     * parallel instead of blocking the whole page on them.
     *
     * The full endpoint is deliberately left untouched for any caller that
     * genuinely needs the blobs inline (e.g. an export).
     */
    @GetMapping("/list")
    public ResponseEntity<?> getStudentsList(
            @RequestParam(required = false) String schoolId,
            @RequestHeader(value = "Accept-Encoding", required = false) String acceptEncoding) {
        if (isBlank(schoolId)) {
            return badRequest("schoolId query parameter is required.");
        }
        return studentCache.toResponse(
                studentCache.getJson(Kind.LIST, schoolId, () -> studentRepository.findListBySchoolId(schoolId)),
                acceptEncoding);
    }

    /**
     * FILE-STORAGE MIGRATION — accepts a student photo upload as a real
     * multipart file, saves it to disk via FileStorageService (which
     * auto-creates the uploads/photos folder on backend startup — see
     * FileStorageService#init()), and returns the relative path the
     * frontend should then send back as Student.photo on the normal
     * save/update call.
     *
     * Deliberately NOT tied to an existing regNo: the frontend uploads the
     * file the moment it's picked (during admission, before the student
     * even has a regNo yet), then just carries the returned path along in
     * the regular JSON save.
     */
    @PostMapping("/files/photo")
    public ResponseEntity<?> uploadPhoto(@RequestParam("file") MultipartFile file,
                                          @RequestParam String schoolId) {
        if (isBlank(schoolId)) {
            return badRequest("schoolId is required.");
        }
        try {
            String path = fileStorageService.storePhoto(file);
            return ResponseEntity.ok(Collections.singletonMap("path", path));
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("Could not store photo."));
        }
    }

    /**
     * Same as /files/photo above, but for the B-Form / certificate upload
     * (image or PDF). Returns the relative path to send back as
     * Student.certData.
     */
    @PostMapping("/files/bform")
    public ResponseEntity<?> uploadBform(@RequestParam("file") MultipartFile file,
                                          @RequestParam String schoolId) {
        if (isBlank(schoolId)) {
            return badRequest("schoolId is required.");
        }
        try {
            String path = fileStorageService.storeBform(file);
            return ResponseEntity.ok(Collections.singletonMap("path", path));
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("Could not store B-Form file."));
        }
    }

    /**
     * MEDIA TOKEN — hands the page a short-lived token it appends to
     * /{regNo}/photo and /{regNo}/bform image URLs as ?mt=... . Needed because
     * an <img src> request cannot carry the Authorization header (that was the
     * cause of photos not loading when they were moved out of the database).
     * This call itself is normally authenticated (Bearer), and the token is
     * scoped to the authenticated school only. See SchoolSessionService.
     */
    @GetMapping("/media-token")
    public ResponseEntity<?> getMediaToken(jakarta.servlet.http.HttpServletRequest request) {
        Object schoolId = request.getAttribute(com.softschool.backend.security.SchoolSessionService.SCHOOL_ID_ATTRIBUTE);
        if (schoolId == null || schoolId.toString().isBlank()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(errorBody("Missing school session."));
        }
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("token", schoolSessionService.issueMediaToken(schoolId.toString()));
        body.put("expiresInSeconds", com.softschool.backend.security.SchoolSessionService.getMediaTokenTtlSeconds());
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store, private, max-age=0")
                .body(body);
    }

    /**
     * Serves ONE student's photo as real image bytes rather than as base64
     * text embedded in a JSON payload (see /list above for why).
     *
     * Three wins over inlining it:
     *   1. Decoding the base64 back to bytes here removes the ~33% size
     *      penalty base64 adds.
     *   2. A real URL is cacheable — the Cache-Control header below means
     *      the browser re-reads an unchanged photo from its own disk cache
     *      instead of the network on every subsequent page load.
     *   3. The browser fetches these in parallel, after the table has
     *      already rendered, so photos no longer sit on the critical path.
     *
     * Accepts photos stored either as a bare base64 string or as a full
     * "data:image/jpeg;base64,...." data URI, since both shapes exist in
     * the table depending on when the row was written.
     */
    @GetMapping("/{regNo}/photo")
    public ResponseEntity<?> getStudentPhoto(@PathVariable String regNo,
                                            @RequestParam(required = false) String schoolId) {
        if (isBlank(schoolId)) {
            return badRequest("schoolId query parameter is required.");
        }
        return serveCachedFile(schoolId, "photo", regNo, Student::getPhoto);
    }

    /**
     * FILE-STORAGE MIGRATION — mirrors getStudentPhoto above, but for the
     * B-Form / certificate scan (Student.certData). Previously certData was
     * only ever shipped inline as a base64 data URI inside the full student
     * JSON; this endpoint lets the frontend fetch/preview/download it as a
     * real file the same way photos already work, and is what the file
     * actually resolves to once it's stored on disk instead of in the DB.
     */
    @GetMapping("/{regNo}/bform")
    public ResponseEntity<?> getStudentBform(@PathVariable String regNo,
                                              @RequestParam(required = false) String schoolId) {
        if (isBlank(schoolId)) {
            return badRequest("schoolId query parameter is required.");
        }
        return serveCachedFile(schoolId, "bform", regNo, Student::getCertData);
    }

    /**
     * Shared by getStudentPhoto/getStudentBform. Looks the file up in the
     * server cache first; only on a miss does it load the student row,
     * read/decode the file and remember the resulting bytes.
     *
     * SERVER CACHE — previously every one of the browser's per-student image
     * requests loaded that student's WHOLE row (all LONGTEXT columns) from
     * MySQL and, for legacy rows, base64-decoded it again. With 500+
     * students that was 500+ row loads on every page open. The decoded bytes
     * are now kept in memory (bounded by app.cache.students.files-max-mb) and
     * dropped automatically when that student's row changes.
     *
     * The response headers are unchanged: "no-store" is still sent, so the
     * BROWSER never keeps the file — only this server's memory does.
     */
    private ResponseEntity<?> serveCachedFile(String schoolId, String type, String regNo,
                                              java.util.function.Function<Student, String> column) {
        CachedFile file;
        try {
            file = studentCache.getFile(schoolId, type, regNo, () -> {
                Student student = studentRepository.findByRegNoAndSchoolId(regNo, schoolId).orElse(null);
                return student == null ? null : loadStoredFile(column.apply(student));
            });
        } catch (UncheckedIOException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(errorBody("Could not read file."));
        }
        if (file == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .header("Content-Type", file.mediaType())
                // Do not cache this URL in the browser: the URL is based on
                // the student's regNo, so a replacement photo uses the same
                // URL. A long browser cache lifetime made a newly saved photo
                // appear missing/stale until the browser cache expired.
                .header("Cache-Control", "no-store, private, max-age=0")
                .header("Content-Length", String.valueOf(file.bytes().length))
                .body(file.bytes());
    }

    /**
     * Turns the given Student.photo / Student.certData value into real bytes.
     * Returns null when there is nothing usable (the endpoint then answers
     * 404, exactly as before). Throws UncheckedIOException only when a file
     * that should exist on disk cannot be read.
     *
     * Handles BOTH shapes that can exist in the table:
     *   - NEW rows: a relative path into the uploads/ folder written by
     *     FileStorageService (e.g. "photos/uuid.jpg") — read straight off
     *     disk.
     *   - OLD rows saved before the file-storage migration: the file's full
     *     base64 content, either bare or as a "data:image/...;base64,...."
     *     URI. The "data:<type>;" header is client-controlled and is
     *     IGNORED — the Content-Type is derived from the decoded bytes, so
     *     a stored "data:text/html;..." value can never be served back as an
     *     executable page.
     */
    private CachedFile loadStoredFile(String stored) {
        if (isBlank(stored)) {
            return null;
        }
        String raw = stored.trim();

        if (fileStorageService.isManagedPath(raw)) {
            Path path = fileStorageService.resolve(raw);
            if (!Files.exists(path)) {
                // DB points at a file that no longer exists on disk.
                return null;
            }
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(path);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            // Trust the bytes, not the filename: only real image/PDF content is served.
            String mediaType = FileStorageService.detectMediaType(bytes);
            return mediaType == null ? null : new CachedFile(bytes, mediaType);
        }

        int comma = raw.indexOf(',');
        if (raw.startsWith("data:") && comma > 0) {
            raw = raw.substring(comma + 1);
        }
        raw = raw.replaceAll("\\s", "");

        byte[] bytes;
        try {
            bytes = java.util.Base64.getDecoder().decode(raw);
        } catch (IllegalArgumentException e) {
            // Not decodable base64 either - treat it as "nothing usable"
            // rather than throwing a 500, so the frontend just falls back
            // to its generated initials avatar / "no document" state.
            return null;
        }
        String mediaType = FileStorageService.detectMediaType(bytes);
        return mediaType == null ? null : new CachedFile(bytes, mediaType);
    }

    private String guessMediaType(String filename) {
        String lower = filename.toLowerCase();
        if (lower.endsWith(".png"))  return "image/png";
        if (lower.endsWith(".gif"))  return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".pdf"))  return "application/pdf";
        return "image/jpeg"; // .jpg/.jpeg and anything else image-like
    }

    @GetMapping("/{regNo}")
    public ResponseEntity<?> getStudent(@PathVariable String regNo, @RequestParam String schoolId) {
        if (isBlank(schoolId)) {
            return badRequest("schoolId query parameter is required.");
        }
        return studentRepository.findByRegNoAndSchoolId(regNo, schoolId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{regNo}")
    public ResponseEntity<?> deleteStudent(@PathVariable String regNo, @RequestParam String schoolId) {
        if (isBlank(schoolId)) {
            return badRequest("schoolId query parameter is required.");
        }
        return studentRepository.findByRegNoAndSchoolId(regNo, schoolId).map(s -> {
            s.setStatus("dropped");
            studentRepository.save(s);
            return ResponseEntity.ok().build();
        }).orElse(ResponseEntity.notFound().build());
    }

    private boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper CUSTOM_JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();
    private static final java.util.regex.Pattern CUSTOM_FIELD_KEY =
            java.util.regex.Pattern.compile("^custom_[a-z0-9_]{1,50}$");

    /**
     * Shape check for Student.customFields: a JSON object, at most 60 keys named custom_*,
     * every value a string of at most 2000 characters, whole text under 100,000 characters.
     * Blank is allowed (means "no custom values"). Whether a key is still a field the school
     * defines is the frontend's concern; the server only guarantees it stores nothing odd.
     */
    private boolean isValidCustomFields(String json) {
        if (json.trim().isEmpty()) return true;
        if (json.length() > 100_000) return false;
        try {
            com.fasterxml.jackson.databind.JsonNode root = CUSTOM_JSON.readTree(json);
            if (root == null || !root.isObject() || root.size() > 60) return false;
            java.util.Iterator<java.util.Map.Entry<String, com.fasterxml.jackson.databind.JsonNode>> it = root.fields();
            while (it.hasNext()) {
                java.util.Map.Entry<String, com.fasterxml.jackson.databind.JsonNode> e = it.next();
                if (!CUSTOM_FIELD_KEY.matcher(e.getKey()).matches()) return false;
                if (!e.getValue().isTextual() || e.getValue().asText().length() > 2000) return false;
            }
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    private ResponseEntity<?> badRequest(String message) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(errorBody(message));
    }

    private Map<String, String> errorBody(String message) {
        return Collections.singletonMap("error", message);
    }
}
