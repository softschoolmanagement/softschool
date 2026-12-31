package com.softschool.backend.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.softschool.backend.model.DropoutStaffRecord;
import com.softschool.backend.model.Finance;
import com.softschool.backend.model.Staff;
import com.softschool.backend.model.Student;
import com.softschool.backend.repository.DropoutStaffRecordRepository;
import com.softschool.backend.repository.FinanceRepository;
import com.softschool.backend.repository.StaffRepository;
import com.softschool.backend.repository.StudentRepository;
import com.softschool.backend.service.DataCacheService;
import com.softschool.backend.service.DataCacheService.Dep;
import com.softschool.backend.service.PlanEnforcementService;
import com.softschool.backend.service.StudentCacheService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * ALL finance logic — student fee ledgers, individual student fines, staff
 * salary payments, and staff salary advances — lives in this one
 * controller now, backed by the single Finance entity/FinanceRepository.
 * Replaces the old FinanceController + SalaryController (which in turn
 * used to be split across StudentFinance/FineRecord/SalaryRecord and 3
 * repositories).
 *
 * SCHOOL SCOPING: every endpoint requires schoolId (School.schoolId, e.g.
 * "SS_77_1") — as a query param on GETs, in the JSON body on POSTs — and
 * every lookup/save goes through it, exactly like StaffController scopes
 * Staff by schoolId. This is what lets two schools each have a student or
 * staff member with the same regNo/staffId without ever seeing or
 * affecting each other's fee ledgers, fines, salaries, or advances.
 */
@RestController
@RequestMapping("/api/finance")
public class FinanceController {

    @Autowired private StudentRepository studentRepository;
    @Autowired private StaffRepository staffRepository;
    @Autowired private FinanceRepository financeRepository;
    @Autowired private DropoutStaffRecordRepository dropoutStaffRecordRepository;
    @Autowired private PlanEnforcementService planEnforcementService;
    @Autowired private com.softschool.backend.service.WhatsAppService whatsAppService;
    // PERFORMANCE: the dashboard and Manage Finance poll the read endpoints below. Their finished JSON is
    // cached per school and rebuilt only after a finance row of that school changes (see
    // DataCacheInvalidationListener). The request proxy is only used to read Accept-Encoding.
    @Autowired private DataCacheService dataCache;
    @Autowired private StudentCacheService studentCache;
    @Autowired private HttpServletRequest currentRequest;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // =========================================================
    // 1. STUDENT FEE STATUS — get or initialize (with roll-over)
    // =========================================================
    @GetMapping("/status/{regNoOrId}/{monthKey}")
    public ResponseEntity<?> getStudentFinance(@PathVariable String regNoOrId,
                                                @PathVariable String monthKey,
                                                @RequestParam String schoolId) {
        if (isBlank(schoolId)) return badRequest("schoolId is required.");

        // BUGFIX — "Dashboard shows Expected Fees before a single voucher
        // was ever generated": this GET endpoint used to call
        // getOrCreateStudentFeeMaster(), which PERSISTS a brand-new Finance
        // row (with a real netPayable) the very first time anyone merely
        // opens a student's fee page — Manage Student Fees does this
        // automatically for every student in a class the moment you click
        // into it, just to render the table. GET /status-all/{monthKey}
        // (what the Dashboard sums for "Expected Fees") has no way to tell
        // "this row exists because someone actually billed this student"
        // apart from "this row exists because someone merely looked at
        // their fee page" — both looked identical in the database. So
        // opening classes to browse could silently manufacture thousands
        // of rupees of "Expected Fees" with no voucher ever generated.
        //
        // Fix: a plain read never writes anything. If a real row already
        // exists (a fine, payment, or voucher generation created it), it's
        // returned as before. If not, compute and return the SAME preview
        // the page needs to render — arrears, discounts, net payable — but
        // do not save it. The row is only ever persisted for real by an
        // actual write action (/add-fine, /pay), never by looking.
        Optional<Finance> existing = financeRepository.findByRegNoAndMonthKeyAndRecordTypeAndSchoolId(
                regNoOrId, monthKey, Finance.TYPE_STUDENT_FEE, schoolId);
        Finance f;
        if (existing.isPresent()) {
            f = existing.get();
            // Reconcile older rows where the monthly bill was already paid with
            // the fine included, but the individual FINE row or the master's
            // running fineAmount was left pending by an earlier payment flow.
            settleCoveredFineRecords(f, schoolId);
        } else {
            f = previewStudentFeeMaster(regNoOrId, monthKey, schoolId);
            if (f == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody("Student not found."));
            }
        }
        return ResponseEntity.ok(f);
    }

    /**
     * Same calculation as getOrCreateStudentFeeMaster() below (gross fee,
     * rolled-over arrears, profile discounts, net payable) but NEVER saves
     * it — used only by the plain GET /status read path above, so simply
     * viewing a student's fee page can never manufacture a billed row.
     * Returns null only if regNoOrId doesn't resolve to a student in this school.
     */
    private Finance previewStudentFeeMaster(String regNoOrId, String monthKey, String schoolId) {
        Student student = findStudentInSchool(regNoOrId, schoolId);
        if (student == null) {
            return null;
        }

        double previousArrears = previousOutstandingBalance(student, monthKey, schoolId);

        Finance f = new Finance();
        f.setSchoolId(schoolId);
        f.setRecordType(Finance.TYPE_STUDENT_FEE);
        f.setRegNo(student.getRegNo());
        f.setStudentName(student.getFullName());
        f.setStudentClass(student.getStudentClass());
        f.setSection(student.getSection());
        f.setGuardianName(student.getGuardianName());
        f.setBaseTuitionFee(student.getStandardFee());
        f.setTransportFee(student.getTransportFee());
        f.setOtherCharges(previousArrears); // roll-over arrears
        f.setMonthKey(monthKey);

        double profileDiscount = nz(student.getTuitionDiscount())
                + nz(student.getTransportDiscount())
                + nz(student.getSiblingDiscount());
        f.setTotalDiscountApplied(profileDiscount);

        f.calculateNetPayable();
        return f; // NOT saved — preview only.
    }

    /**
     * Finds this student's STUDENT_FEE master row for the month, or creates
     * AND PERSISTS it (rolling over the previous month's remaining balance
     * as arrears). Only called from real write actions below (/add-fine,
     * /pay) — a fine or a payment genuinely needs a real row to record
     * itself against, so those must still initialize one on first touch.
     * The plain GET /status read path above uses previewStudentFeeMaster()
     * instead, which computes the same thing without saving.
     * Returns null only if regNoOrId doesn't resolve to a student in this school.
     */
    private Finance getOrCreateStudentFeeMaster(String regNoOrId, String monthKey, String schoolId) {
        // Resolve the current roster record first.  Do not return an old
        // finance row for a student who has since been archived.
        Student student = findStudentInSchool(regNoOrId, schoolId);
        if (student == null) {
            return null;
        }

        Optional<Finance> existing = financeRepository.findByRegNoAndMonthKeyAndRecordTypeAndSchoolId(
                regNoOrId, monthKey, Finance.TYPE_STUDENT_FEE, schoolId);
        if (existing.isPresent()) {
            return existing.get();
        }

        double previousArrears = previousOutstandingBalance(student, monthKey, schoolId);

        Finance f = new Finance();
        f.setSchoolId(schoolId);
        f.setRecordType(Finance.TYPE_STUDENT_FEE);
        f.setRegNo(student.getRegNo());
        f.setStudentName(student.getFullName());
        f.setStudentClass(student.getStudentClass());
        f.setSection(student.getSection());
        f.setGuardianName(student.getGuardianName());
        f.setBaseTuitionFee(student.getStandardFee());
        f.setTransportFee(student.getTransportFee());
        f.setOtherCharges(previousArrears); // roll-over arrears
        f.setMonthKey(monthKey);

        // BUGFIX — "Dashboard Expected/Pending doesn't match Manage Finance":
        // this row's netPayable used to be computed purely from gross fee +
        // arrears + fine, with totalDiscountApplied left at 0 — the
        // student's profile discounts (tuitionDiscount/transportDiscount/
        // siblingDiscount) were only ever applied client-side in Manage
        // Finance's computeFeeBreakdown(), never persisted here. Seed the
        // ledger with them now so /status-all's netPayable (which the
        // Dashboard sums for Expected/Pending Fees) matches the discounted
        // total Manage Finance already shows.
        double profileDiscount = nz(student.getTuitionDiscount())
                + nz(student.getTransportDiscount())
                + nz(student.getSiblingDiscount());
        f.setTotalDiscountApplied(profileDiscount);

        f.calculateNetPayable();
        return financeRepository.save(f);
    }

    /**
     * Carries the latest earlier unpaid ledger balance forward even when the
     * school skips a billing month between academic sessions. If there is no
     * persisted fee ledger yet, the student's saved opening arrears are used.
     */
    private double previousOutstandingBalance(Student student, String monthKey, String schoolId) {
        if (student == null || isBlank(student.getRegNo()) || isBlank(monthKey)) {
            return student != null ? nz(student.getArrears()) : 0.0;
        }
        try {
            YearMonth.parse(monthKey, DateTimeFormatter.ofPattern("yyyy-MM"));
        } catch (Exception e) {
            return nz(student.getArrears());
        }

        Finance latestLedger = null;
        double pendingFineAmount = 0.0;
        for (Finance record : financeRepository.findBySchoolIdAndRegNo(schoolId, student.getRegNo())) {
            String recordMonth = record.getMonthKey();
            if (isBlank(recordMonth) || recordMonth.compareTo(monthKey) >= 0) continue;

            if (Finance.TYPE_STUDENT_FEE.equals(record.getRecordType())
                    && (latestLedger == null
                        || recordMonth.compareTo(latestLedger.getMonthKey()) > 0)) {
                latestLedger = record;
            } else if (Finance.TYPE_FINE.equals(record.getRecordType()) && !isFinePaid(record)) {
                pendingFineAmount += nz(record.getAmount());
            }
        }

        double ledgerBalance = latestLedger != null
                ? nz(latestLedger.getRemainingBalance())
                : nz(student.getArrears());
        return Math.max(ledgerBalance, pendingFineAmount);
    }

    /**
     * BUGFIX — "paying a defaulter who's been deleted from Manage Students
     * silently does nothing": processPayment() below used to resolve the
     * bill to pay down via getOrCreateStudentFeeMaster(), which — via
     * findStudentInSchool() — requires the linked student to currently be
     * "active". That gate exists to stop a NEW bill from ever being
     * created/extended for someone no longer enrolled, which is correct.
     * But it was the ONLY path processPayment() had, so it also blocked
     * paying down a bill that was already legitimately created while the
     * student WAS active — exactly the case a Fee Defaulter who has since
     * been dropped is in. The request was quietly rejected ("Student not
     * found"), so the money was never actually recorded anywhere durable:
     * the frontend's own feePayments array is local/session-only (the
     * backend has no column for it — see manage-finance.js's
     * saveStudentsCache), so nothing survived a page refresh, a different
     * device, or the next status-all poll — the payment looked like it
     * "didn't update" because, on the server, it truly never happened.
     *
     * Fix: for a PAYMENT specifically, look for the Finance row directly by
     * regNo/monthKey/schoolId first — with no active-roster requirement —
     * since collecting money against a bill that already exists must always
     * be allowed regardless of the student's current roster status. Only
     * fall back to the active-gated getOrCreateStudentFeeMaster() (which
     * can legitimately CREATE a new row) when no bill exists yet for this
     * student+month — there is nothing to pay down for a student who was
     * never billed in the first place, active or not.
     */
    private Finance getStudentFeeMasterForPayment(String regNoOrId, String monthKey, String schoolId) {
        Optional<Finance> existing = financeRepository.findByRegNoAndMonthKeyAndRecordTypeAndSchoolId(
                regNoOrId, monthKey, Finance.TYPE_STUDENT_FEE, schoolId);
        if (existing.isPresent()) {
            return existing.get();
        }
        return getOrCreateStudentFeeMaster(regNoOrId, monthKey, schoolId);
    }

    // =========================================================
    // 2. ALL STUDENTS WITH FINES FOR A MONTH
    // =========================================================
    @GetMapping("/all-fines/{monthKey}")
    public ResponseEntity<?> getAllFines(@PathVariable String monthKey, @RequestParam String schoolId) {
        if (isBlank(schoolId)) return badRequest("schoolId is required.");

        // BUGFIX — "delete a student, their fine disappears from the
        // dashboard/finance totals": this used to filter out any row whose
        // linked student is no longer "active" (isActiveStudentInSchool),
        // which meant the instant a student was soft-deleted (status ->
        // "dropped" — see StudentController#deleteStudent), any fine they'd
        // already been charged this month vanished from every screen that
        // reads this endpoint, even though the fine (and any money already
        // collected against it) genuinely happened. A student's current
        // status must never rewrite finance history — see the identical fix
        // on /status-all and /fine-details below.
        List<Finance> allRecords = financeRepository.findByMonthKeyAndRecordTypeAndSchoolId(
                monthKey, Finance.TYPE_STUDENT_FEE, schoolId);
        List<Finance> withFines = allRecords.stream()
                .filter(f -> f.getFineAmount() != null && f.getFineAmount() > 0)
                .collect(Collectors.toList());
        return ResponseEntity.ok(withFines);
    }

    // =========================================================
    // 2b. ALL STUDENT FEE STATUS FOR A MONTH (bulk — used by the frontend's
    //     school-wide/class-wide "Collected"/"Pending" totals so they read
    //     the persisted backend ledger instead of a browser-only cache
    //     that gets wiped on every page refresh)
    // =========================================================
    @GetMapping("/status-all/{monthKey}")
    public ResponseEntity<?> getAllStudentFeeStatus(@PathVariable String monthKey, @RequestParam String schoolId) {
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        // BUGFIX — "delete a student and their collected fees vanish from
        // the Dashboard / Manage Finance totals": this endpoint is the
        // authoritative source every "Collected"/"Pending"/"Total Revenue"
        // figure (main.js's calculateFinancials, manage-finance.js's
        // updateFeeStatsHeader/updateClassFeeStats) sums across the whole
        // school. It used to drop any row whose linked student was no
        // longer "active" (isActiveStudentInSchool) — so the moment a
        // student was soft-deleted (StudentController#deleteStudent just
        // flips status to "dropped", it never removes the Finance row),
        // money that had genuinely already been paid in for this billing
        // month disappeared from every revenue figure on the site, and Net
        // Profit/Total Revenue went wrong along with it. A student's
        // CURRENT status must never rewrite what already happened
        // financially — billing NEW fees onto a dropped student is still
        // blocked (findStudentInSchool()/getOrCreateStudentFeeMaster()
        // still require an active student), but reading back rows that
        // already exist must not be. Front-end billing tables/selectors
        // separately re-filter to active students for anything actionable
        // (Pay Bill, Generate Voucher, etc.), so this doesn't resurrect a
        // dropped student anywhere they could actually be billed again.
        return cachedJson(schoolId, "fin-status-all|" + monthKey,
                () -> financeRepository.findByMonthKeyAndRecordTypeAndSchoolId(
                        monthKey, Finance.TYPE_STUDENT_FEE, schoolId));
    }

    // =========================================================
    // 2c. PERSIST A STUDENT'S BILL THE MOMENT A VOUCHER IS GENERATED
    // =========================================================
    /**
     * FEATURE — "when I generate any voucher, the amount should count as
     * Expected Fees straight away."
     *
     * Generating a voucher (manage-finance.js's recordVoucherGeneration) only
     * ever wrote to the TYPE_VOUCHER bucket via PUT /vouchers — a note that
     * says "this voucher was printed" — and never touched the real Finance
     * TYPE_STUDENT_FEE billing row that /status-all sums for the Dashboard's
     * Expected Fees and Manage Finance's own totals. That row was only ever
     * created by /add-fine or an actual payment, so a freshly generated
     * voucher with no fine and no payment yet showed nothing as billed,
     * even though a real voucher had just been handed to a parent.
     *
     * This reuses getOrCreateStudentFeeMaster() — the exact same row every
     * fine/payment already creates, with the exact same discount/arrears
     * roll-over logic — so nothing about how the row is built changes. Only
     * WHEN it gets created changes: now also at the moment of voucher
     * generation, not only at the moment of a fine or a payment.
     *
     * Deliberately narrower than the old "reading a fee page persists a
     * row" behaviour that a previous fix (see /status/{regNoOrId}/{monthKey}
     * above) removed: that one fired on a passive read (opening a class to
     * browse it), so merely looking around could manufacture Expected Fees
     * with no voucher ever generated. This one only fires on an explicit,
     * user-initiated action — clicking Generate Voucher — so it can't be
     * triggered by simply navigating the app.
     *
     * Idempotent: calling it again for the same student+month (e.g. a
     * second "Generate" click, or the frontend retrying after a dropped
     * connection) returns the SAME existing row rather than creating a
     * duplicate or resetting anything already billed/paid against it.
     */
    @PostMapping("/generate-voucher")
    @Transactional
    public ResponseEntity<?> generateVoucherBilling(@RequestBody Map<String, Object> payload) {
        String schoolId = str(payload, "schoolId");
        String regNo = str(payload, "regNo");
        String monthKey = str(payload, "monthKey");

        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_FINANCE);
        if (isBlank(regNo) || isBlank(monthKey)) {
            return badRequest("regNo and monthKey are required.");
        }

        Finance f = getOrCreateStudentFeeMaster(regNo, monthKey, schoolId);
        if (f == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody("Student not found."));
        }

        // BUGFIX — "Dashboard Generated/Pending never match what Manage
        // Finance actually shows": getOrCreateStudentFeeMaster() above
        // computes this row's netPayable purely from server-side state
        // (roster standardFee/transportFee/profile discounts + whatever
        // arrears IT thinks were rolled over from last month's own
        // remainingBalance). manage-finance.js's own voucher engine
        // (computeFeeBreakdown/recordVoucherGeneration) is the one the
        // admin actually sees on the printed voucher, and it can legally
        // differ — an on-the-spot custom fee row, a bulk discount, or the
        // admin explicitly opting OUT of the arrears roll-forward (the
        // "Carry forward previous pending balance" checkbox) all only ever
        // lived client-side and were never sent here. So this row silently
        // recomputed its own, potentially different, total every time —
        // which is exactly why the Dashboard (which sums THIS row) could
        // show a different Pending/Expected than Manage Finance forever,
        // and why an unpaid remainder didn't roll into next month's
        // voucher correctly (next month's rollover reads THIS row's
        // remainingBalance, so if this row's total was wrong, the carried
        // arrears were wrong too).
        //
        // Fix: accept the already-computed breakdown from the voucher that
        // was actually generated (manage-finance.js's `f` object — the
        // same source of truth Manage Finance's own header totals use) and
        // overwrite this row's charge fields with it whenever it's
        // supplied, then recalculate. This keeps a single source of truth:
        // whatever Manage Finance shows the admin is now exactly what gets
        // persisted here, so the Dashboard and next month's arrears
        // roll-forward both agree with it. Fully backward compatible — a
        // caller that sends only regNo/monthKey/schoolId (older frontend,
        // or any other integration) still gets the old server-computed row
        // untouched.
        Double tuition = doubleOrNull(payload, "baseTuitionFee");
        Double transport = doubleOrNull(payload, "transportFee");
        Double otherCharges = doubleOrNull(payload, "otherCharges"); // rolled-over arrears + any custom fee rows, combined
        Double discountApplied = doubleOrNull(payload, "totalDiscountApplied");
        Double fineTotal = doubleOrNull(payload, "totalFineCharged");

        boolean hasBreakdown = tuition != null || transport != null || otherCharges != null
                || discountApplied != null || fineTotal != null;
        double overpaidBefore = Math.max(0.0, nz(f.getPaidAmount()) - nz(f.getNetPayable()));
        if (hasBreakdown) {
            if (tuition != null) f.setBaseTuitionFee(tuition);
            if (transport != null) f.setTransportFee(transport);
            if (otherCharges != null) f.setOtherCharges(otherCharges);
            if (discountApplied != null) f.setTotalDiscountApplied(discountApplied);
            // totalFineCharged must only ever grow (see its own field doc on
            // Finance) — never let a stale/smaller client figure roll it
            // backwards and silently erase a fine charged after the client
            // snapshot was taken.
            if (fineTotal != null && fineTotal > nz(f.getTotalFineCharged())) {
                f.setTotalFineCharged(fineTotal);
            }
            f.calculateNetPayable();
            f = financeRepository.save(f);
        }

        // FEATURE — advance fees: a student who has paid ahead has this bill
        // settled from the advance straight away. Safe to repeat: only what is
        // still unpaid is ever taken. Runs before the WhatsApp message so the
        // parent is told the real balance.
        returnUnneededFeeAdvance(f, overpaidBefore);
        applyFeeAdvance(f);

        // Settings > WhatsApp "Fee Voucher": message the parent once per student per month
        // (background; de-duplicated, so editing/re-saving a voucher never re-sends).
        whatsAppService.notifyVoucher(schoolId, regNo, monthKey, nz(f.getNetPayable()), nz(f.getRemainingBalance()));

        return ResponseEntity.ok(f);
    }

    // =========================================================
    // 2d. TRANSFER STUDENT FINANCE HISTORY DURING PROMOTION
    // =========================================================
    @PostMapping("/promote-student-finances")
    @Transactional
    public ResponseEntity<?> transferPromotedStudentFinances(@RequestBody Map<String, Object> payload) {
        String schoolId = str(payload, "schoolId");
        String sourceRegNo = str(payload, "sourceRegNo");
        String targetRegNo = str(payload, "targetRegNo");
        String nextSessionMonth = str(payload, "nextSessionMonth");

        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        if (isBlank(sourceRegNo) || isBlank(targetRegNo) || isBlank(nextSessionMonth)) {
            return badRequest("sourceRegNo, targetRegNo and nextSessionMonth are required.");
        }
        if (sourceRegNo.equals(targetRegNo)) {
            return badRequest("Source and destination registration numbers must be different.");
        }
        try {
            YearMonth.parse(nextSessionMonth, DateTimeFormatter.ofPattern("yyyy-MM"));
        } catch (Exception e) {
            return badRequest("nextSessionMonth must use yyyy-MM format.");
        }

        // A response may be lost after the transaction commits. Return the
        // original result on retry instead of recalculating or moving data a
        // second time.
        for (Finance completed : financeRepository.findByRecordTypeAndSchoolIdOrderByCreatedAtAsc(
                Finance.TYPE_PROMOTION_TRANSFER, schoolId)) {
            try {
                JsonNode marker = objectMapper.readTree(completed.getPayloadJson());
                if (sourceRegNo.equals(marker.path("sourceRegNo").asText())
                        && targetRegNo.equals(marker.path("targetRegNo").asText())) {
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("success", true);
                    result.put("sourceRegNo", sourceRegNo);
                    result.put("targetRegNo", targetRegNo);
                    result.put("carryForwardAmount", marker.path("carryForwardAmount").asDouble(0));
                    result.put("alreadyTransferred", true);
                    return ResponseEntity.ok(result);
                }
            } catch (Exception ignored) {
                // Ignore malformed markers and continue looking.
            }
        }

        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_FINANCE);
        Optional<Student> sourceOpt = studentRepository.findByRegNoAndSchoolId(sourceRegNo, schoolId);
        Optional<Student> targetOpt = studentRepository.findByRegNoAndSchoolId(targetRegNo, schoolId);
        if (sourceOpt.isEmpty() || targetOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody("Source or promoted student was not found."));
        }
        Student source = sourceOpt.get();
        Student target = targetOpt.get();
        if (!"promoted".equalsIgnoreCase(source.getStatus())) {
            return badRequest("The source student must be marked promoted before finance can be transferred.");
        }
        if (target.getStatus() != null && !"active".equalsIgnoreCase(target.getStatus())) {
            return badRequest("The destination student must be active.");
        }

        List<Finance> sourceRecords = financeRepository.findBySchoolIdAndRegNo(schoolId, sourceRegNo);
        Finance latestPriorLedger = null;
        Finance latestLedgerOverall = null;
        double pendingFineBeforeSession = 0.0;
        double pendingFineOverall = 0.0;
        for (Finance record : sourceRecords) {
            String recordMonth = record.getMonthKey();
            if (isBlank(recordMonth)) continue;

            if (Finance.TYPE_STUDENT_FEE.equals(record.getRecordType())) {
                if (latestLedgerOverall == null
                        || recordMonth.compareTo(latestLedgerOverall.getMonthKey()) > 0) {
                    latestLedgerOverall = record;
                }
                if (recordMonth.compareTo(nextSessionMonth) < 0
                        && (latestPriorLedger == null
                            || recordMonth.compareTo(latestPriorLedger.getMonthKey()) > 0)) {
                    latestPriorLedger = record;
                }
            } else if (Finance.TYPE_FINE.equals(record.getRecordType()) && !isFinePaid(record)) {
                pendingFineOverall += nz(record.getAmount());
                if (recordMonth.compareTo(nextSessionMonth) < 0) {
                    pendingFineBeforeSession += nz(record.getAmount());
                }
            }
        }
        double carryForwardAmount = latestPriorLedger != null
                ? nz(latestPriorLedger.getRemainingBalance())
                : nz(source.getArrears());
        carryForwardAmount = Math.max(carryForwardAmount, pendingFineBeforeSession);
        double promotionCarryTrackingAmount = latestLedgerOverall != null
                ? nz(latestLedgerOverall.getRemainingBalance())
                : carryForwardAmount;
        promotionCarryTrackingAmount = Math.max(promotionCarryTrackingAmount, pendingFineOverall);

        List<Finance> ledgerRowsToMove = new ArrayList<>();
        for (Finance record : sourceRecords) {
            if (Finance.TYPE_STUDENT_FEE.equals(record.getRecordType())
                    || Finance.TYPE_FINE.equals(record.getRecordType())
                    || Finance.TYPE_FEE_ADVANCE.equals(record.getRecordType())) {   // an unused advance follows the student
                record.setRegNo(targetRegNo);
                ledgerRowsToMove.add(record);
            }
        }
        if (!ledgerRowsToMove.isEmpty()) {
            financeRepository.saveAll(ledgerRowsToMove);
        }

        int movedVouchers = transferBulkStudentReferences(
                Finance.TYPE_VOUCHER, schoolId, sourceRegNo, targetRegNo,
                promotionCarryTrackingAmount, target);
        int movedCustomFees = transferBulkStudentReferences(
                Finance.TYPE_CUSTOM_FEE, schoolId, sourceRegNo, targetRegNo,
                promotionCarryTrackingAmount, target);

        target.setArrears(carryForwardAmount);
        studentRepository.save(target);

        Finance marker = new Finance();
        marker.setSchoolId(schoolId);
        marker.setRecordType(Finance.TYPE_PROMOTION_TRANSFER);
        marker.setRegNo(targetRegNo);
        marker.setStudentName(target.getFullName());
        marker.setStudentClass(target.getStudentClass());
        marker.setMonthKey(nextSessionMonth);
        try {
            Map<String, Object> markerPayload = new LinkedHashMap<>();
            markerPayload.put("sourceRegNo", sourceRegNo);
            markerPayload.put("targetRegNo", targetRegNo);
            markerPayload.put("nextSessionMonth", nextSessionMonth);
            markerPayload.put("carryForwardAmount", carryForwardAmount);
            marker.setPayloadJson(objectMapper.writeValueAsString(markerPayload));
        } catch (Exception e) {
            throw new IllegalStateException("Could not record promotion transfer marker.", e);
        }
        financeRepository.save(marker);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("sourceRegNo", sourceRegNo);
        result.put("targetRegNo", targetRegNo);
        result.put("carryForwardAmount", carryForwardAmount);
        result.put("movedLedgerRecords", ledgerRowsToMove.size());
        result.put("movedVoucherRecords", movedVouchers);
        result.put("movedCustomFeeRecords", movedCustomFees);
        result.put("alreadyTransferred", false);
        return ResponseEntity.ok(result);
    }

    private int transferBulkStudentReferences(String recordType,
                                              String schoolId,
                                              String sourceRegNo,
                                              String targetRegNo,
                                              double promotionCarryTrackingAmount,
                                              Student promotedStudent) {
        List<Finance> rows = financeRepository.findByRecordTypeAndSchoolIdOrderByCreatedAtAsc(
                recordType, schoolId);
        List<Finance> changedRows = new ArrayList<>();
        Finance latestVoucherRow = null;
        com.fasterxml.jackson.databind.node.ObjectNode latestVoucher = null;
        String latestVoucherMonth = "";
        String latestVoucherGeneratedAt = "";
        int movedItems = 0;

        for (Finance row : rows) {
            if (isBlank(row.getPayloadJson())) continue;
            try {
                JsonNode parsed = objectMapper.readTree(row.getPayloadJson());
                if (!parsed.isObject()) continue;
                com.fasterxml.jackson.databind.node.ObjectNode item =
                        (com.fasterxml.jackson.databind.node.ObjectNode) parsed;
                boolean changed = false;

                if (Finance.TYPE_VOUCHER.equals(recordType)
                        && sourceRegNo.equals(item.path("studentId").asText())) {
                    item.put("studentId", targetRegNo);
                    String key = item.path("key").asText("");
                    if (key.startsWith(sourceRegNo + "::")) {
                        item.put("key", targetRegNo + key.substring(sourceRegNo.length()));
                    }
                    changed = true;
                    movedItems++;

                    String itemMonth = item.path("monthKey").asText("");
                    String generatedAt = item.path("generatedAt").asText("");
                    if (!isBlank(itemMonth)
                            && (latestVoucher == null
                                || itemMonth.compareTo(latestVoucherMonth) > 0
                                || (itemMonth.equals(latestVoucherMonth)
                                    && generatedAt.compareTo(latestVoucherGeneratedAt) > 0))) {
                        latestVoucher = item;
                        latestVoucherRow = row;
                        latestVoucherMonth = itemMonth;
                        latestVoucherGeneratedAt = generatedAt;
                    }
                } else if (Finance.TYPE_CUSTOM_FEE.equals(recordType)) {
                    JsonNode records = item.get("records");
                    if (records != null && records.isArray()) {
                        for (JsonNode rawRecord : records) {
                            if (rawRecord.isObject()
                                    && sourceRegNo.equals(rawRecord.path("studentId").asText())) {
                                com.fasterxml.jackson.databind.node.ObjectNode customFeeRecord =
                                        (com.fasterxml.jackson.databind.node.ObjectNode) rawRecord;
                                customFeeRecord.put("studentId", targetRegNo);
                                if (!customFeeRecord.path("paid").asBoolean(false)) {
                                    customFeeRecord.put("studentName", promotedStudent.getFullName());
                                    customFeeRecord.put("studentClass", promotedStudent.getStudentClass());
                                    customFeeRecord.put("section", promotedStudent.getSection());
                                    customFeeRecord.put("guardianName", promotedStudent.getGuardianName());
                                }
                                changed = true;
                                movedItems++;
                            }
                        }
                    }
                }

                if (changed) {
                    row.setPayloadJson(objectMapper.writeValueAsString(item));
                    changedRows.add(row);
                }
            } catch (Exception ignored) {
                // Keep unrelated or malformed legacy JSON untouched.
            }
        }

        if (latestVoucher != null && latestVoucherRow != null) {
            JsonNode rawSnapshot = latestVoucher.get("snapshot");
            com.fasterxml.jackson.databind.node.ObjectNode snapshot;
            if (rawSnapshot != null && rawSnapshot.isObject()) {
                snapshot = (com.fasterxml.jackson.databind.node.ObjectNode) rawSnapshot;
            } else {
                snapshot = objectMapper.createObjectNode();
                latestVoucher.set("snapshot", snapshot);
            }
            snapshot.put("promotionCarryTracking", true);
            snapshot.put("promotionCarryAmount", promotionCarryTrackingAmount);
            snapshot.put("promotionCarryAt", LocalDateTime.now().toString());
            try {
                latestVoucherRow.setPayloadJson(objectMapper.writeValueAsString(latestVoucher));
            } catch (Exception e) {
                throw new IllegalStateException("Could not update the promoted student's voucher history.", e);
            }
            if (!changedRows.contains(latestVoucherRow)) changedRows.add(latestVoucherRow);
        }

        if (!changedRows.isEmpty()) financeRepository.saveAll(changedRows);
        return movedItems;
    }

    // =========================================================
    // 3. ADD FINE (to a student)
    // =========================================================
    @PostMapping("/add-fine")
    public ResponseEntity<?> addFine(@RequestBody Map<String, Object> payload) {
        String schoolId = str(payload, "schoolId");
        String regNo = str(payload, "regNo");
        String monthKey = str(payload, "monthKey");
        String reason = str(payload, "reason");
        Double amount = doubleOrNull(payload, "amount");

        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_FINANCE);
        if (isBlank(regNo) || isBlank(monthKey) || amount == null) {
            return badRequest("regNo, monthKey and amount are required.");
        }

        Finance currentMaster = getOrCreateStudentFeeMaster(regNo, monthKey, schoolId);
        if (currentMaster == null) {
            return badRequest("Student not found.");
        }

        /*
         * A fee that has already been fully paid must stay paid.  Putting a
         * newly-added fine back onto that same month's master ledger changes
         * the ledger from Paid to Partial/Pending and makes the already-paid
         * voucher show "Pay Bill" again.  Carry the fine to the next billing
         * month instead.  If this month's fee is not paid, the fine belongs
         * to this month and is included in its voucher as before.
         */
        boolean currentFeePaid = "Paid".equalsIgnoreCase(currentMaster.getPaymentStatus())
                || (currentMaster.getRemainingBalance() != null
                    && currentMaster.getRemainingBalance() <= 0.01);
        String fineMonthKey = currentFeePaid ? nextMonthKey(monthKey) : monthKey;
        Finance master = currentMaster;
        if (!fineMonthKey.equals(monthKey)) {
            master = getOrCreateStudentFeeMaster(regNo, fineMonthKey, schoolId);
            if (master == null) {
                return badRequest("Student not found.");
            }
        }

        master.setFineAmount(nz(master.getFineAmount()) + amount);
        // BUGFIX — Expected Fees must permanently include this fine, even
        // after it's later paid off. fineAmount above still tracks the
        // CURRENTLY UNPAID portion (shrinks as fines are settled — used for
        // "Unpaid Fine" badges/defaulter lists), but totalFineCharged is a
        // running total that only ever grows, and is what
        // Finance#calculateNetPayable() now uses for netPayable/Expected.
        master.setTotalFineCharged(nz(master.getTotalFineCharged()) + amount);
        master.setFineReason(isBlank(master.getFineReason()) ? reason : master.getFineReason() + ", " + reason);
        master.calculateNetPayable();
        financeRepository.save(master);

        Finance fine = new Finance();
        fine.setSchoolId(schoolId);
        fine.setRecordType(Finance.TYPE_FINE);
        fine.setRegNo(master.getRegNo());
        fine.setStudentName(master.getStudentName());
        fine.setStudentClass(master.getStudentClass());
        fine.setSection(master.getSection());
        fine.setGuardianName(master.getGuardianName());
        fine.setMonthKey(fineMonthKey);
        fine.setAmount(amount);
        fine.setReason(reason);
        fine.setPaymentStatus("Pending");
        fine.stampApplyNow();
        financeRepository.save(fine);

        return ResponseEntity.ok(master);
    }

    // =========================================================
    // 4. GENERAL FEE PAYMENT (auto-settles individual fines)
    // =========================================================
    @PostMapping("/pay")
    @Transactional
    public ResponseEntity<?> processPayment(@RequestBody Map<String, Object> payload) {
        String schoolId = str(payload, "schoolId");
        String regNo = str(payload, "regNo");
        String monthKey = str(payload, "monthKey");
        Double amount = doubleOrNull(payload, "amount");
        // BUGFIX — "on-the-spot discount reverts to Pending after refresh":
        // the frontend lets an admin settle a bill using a mix of cash paid
        // + a discount, but this endpoint only ever accounted for `amount`.
        // The discount was only ever recorded in the browser's local cache
        // (as a fake "payment" of method:'discount'), never on the backend
        // ledger, so remainingBalance here never dropped for it — meaning
        // any refresh (which now reads paidAmount/remainingBalance straight
        // from this table) would show the discounted portion as still owed.
        double discount = doubleOr(payload, "discount", 0);

        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_FINANCE);
        if (isBlank(regNo) || isBlank(monthKey) || amount == null) {
            return badRequest("regNo, monthKey and amount are required.");
        }

        // FEATURE — advance fees: `amount` is what goes on this month's bill,
        // `advance` is the extra the parent paid for the coming months. Both are
        // saved in this one transaction.
        double advance = roundMoney(doubleOr(payload, "advance", 0));
        if (advance < 0) return badRequest("advance cannot be negative.");
        if (advance > 0 && amount == 0 && discount <= 0) {
            // Nothing for this month's bill: do not create or touch it, or a month
            // with no voucher yet would start showing as billed.
            Student payer = findStudentInSchool(regNo, schoolId);
            if (payer == null) return badRequest("Student not found.");
            saveFeeAdvanceEntry(schoolId, payer, monthKey, advance, ADVANCE_DEPOSIT,
                    str(payload, "notes"), str(payload, "paymentDate"));
            Map<String, Object> saved = new LinkedHashMap<>();
            saved.put("regNo", payer.getRegNo());
            saved.put("advanceBalance", feeAdvanceBalance(schoolId, payer.getRegNo()));
            whatsAppService.notifyPayment(schoolId, payer.getRegNo(), monthKey, 0, advance,
                    doubleOrNull(payload, "balanceAfter"), str(payload, "paymentDate"));
            return ResponseEntity.ok(saved);
        }
        Student advancePayer = null;
        if (advance > 0) {
            advancePayer = findStudentInSchool(regNo, schoolId);
            if (advancePayer == null) return badRequest("Student not found.");
        }

        // BUGFIX — see getStudentFeeMasterForPayment's own docs: a payment
        // must be able to settle an EXISTING bill regardless of whether the
        // student is still on the active roster (getOrCreateStudentFeeMaster
        // alone would silently reject this for anyone dropped since their
        // last bill — exactly a Fee Defaulter who's since been deleted).
        Finance master = getStudentFeeMasterForPayment(regNo, monthKey, schoolId);
        if (master == null) {
            return badRequest("Student not found.");
        }

        master.setPaidAmount(nz(master.getPaidAmount()) + amount);
        if (discount > 0) {
            master.setTotalDiscountApplied(nz(master.getTotalDiscountApplied()) + discount);
        }
        // BUGFIX — "Reports' Revenue vs Expenses / Net Cash Flow Trend
        // charts show the wrong month for real money collected": this
        // master row is created once (getOrCreateStudentFeeMaster, e.g.
        // when the fee sheet is first opened for the month) and then
        // updated in place every time a payment comes in — but nothing
        // ever recorded WHEN a payment actually happened. Reports.js has
        // always looked for that on lastTransactionDate/paymentDate first,
        // falling back to createdAt (the row's *creation* time) only when
        // nothing else is present — which was always, since this field was
        // declared but never stamped. That silently misattributed revenue
        // to whichever month the bill was first generated instead of the
        // month it was actually paid (e.g. paying off a prior month's
        // arrears, or paying late) — the underlying cause of "the graph
        // doesn't show real revenue". Stamp it on every payment so the
        // charts (and anything else reading it) reflect the true payment date.
        // FEATURE — admin-selectable payment date. The Pay Bill dialog now
        // sends `paymentDate` (yyyy-MM-dd). When present it becomes the date
        // this payment is recorded under (shown on the PAID voucher and used
        // by Reports); when absent/invalid we fall back to "now", exactly the
        // old behaviour, so older clients keep working unchanged.
        applyPaymentDate(master, str(payload, "paymentDate"));
        master.calculateNetPayable();

        // Auto-settle individual fines covered by this payment and remove
        // them from the monthly master's running fine total as well.
        settleCoveredFineRecords(master, schoolId);

        Finance savedMaster = financeRepository.save(master);
        refreshPromotionCarrySnapshot(schoolId, regNo, monthKey, nz(savedMaster.getRemainingBalance()));
        if (advancePayer != null) {
            saveFeeAdvanceEntry(schoolId, advancePayer, monthKey, advance, ADVANCE_DEPOSIT,
                    str(payload, "notes"), str(payload, "paymentDate"));
        }

        // Settings > WhatsApp "Fee Paid": tell the parent (background, after this transaction is saved).
        // The late fine is worked out on the Finance page and is not in this ledger, so the page sends what
        // is really still owed; older pages do not, and the ledger's own balance is used.
        Double balanceAfter = doubleOrNull(payload, "balanceAfter");
        whatsAppService.notifyPayment(schoolId, savedMaster.getRegNo(), monthKey, amount, advance,
                balanceAfter != null ? balanceAfter : nz(savedMaster.getRemainingBalance()), str(payload, "paymentDate"));
        return ResponseEntity.ok(savedMaster);
    }

    // =========================================================
    // 4b. ADVANCE FEES (see Finance.TYPE_FEE_ADVANCE)
    // =========================================================
    private static final String ADVANCE_DEPOSIT = "Deposit";
    private static final String ADVANCE_USED = "Used";
    private static final String ADVANCE_RETURNED = "Returned";

    /**
     * Every student who has ever paid an advance:
     * [{ regNo, balance, deposited, entries: [{ id, kind, amount, monthKey, date, payDate, note }] }]
     * `amount` is signed, so the entries of one student add up to `balance`.
     */
    @GetMapping("/fee-advances")
    public ResponseEntity<?> getFeeAdvances(@RequestParam String schoolId) {
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        return cachedJson(schoolId, "fin-fee-advances", () -> {
            Map<String, List<Finance>> byStudent = new LinkedHashMap<>();
            for (Finance row : financeRepository.findByRecordTypeAndSchoolIdOrderByCreatedAtAsc(
                    Finance.TYPE_FEE_ADVANCE, schoolId)) {
                byStudent.computeIfAbsent(String.valueOf(row.getRegNo()), k -> new ArrayList<>()).add(row);
            }
            List<Map<String, Object>> out = new ArrayList<>();
            byStudent.forEach((regNo, rows) -> {
                double balance = 0.0;
                double deposited = 0.0;
                List<Map<String, Object>> entries = new ArrayList<>();
                for (Finance row : rows) {
                    balance += nz(row.getAmount());
                    if (ADVANCE_DEPOSIT.equals(row.getPaymentStatus())) deposited += nz(row.getAmount());
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("id", row.getId());
                    e.put("kind", row.getPaymentStatus());
                    e.put("amount", nz(row.getAmount()));
                    e.put("monthKey", row.getMonthKey());
                    e.put("date", row.getLastTransactionDate() != null
                            ? row.getLastTransactionDate().toInstant().toString() : null);
                    e.put("payDate", row.getPayDate());
                    e.put("note", row.getReason() != null ? row.getReason() : "");
                    entries.add(e);
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("regNo", regNo);
                m.put("balance", roundMoney(balance));
                m.put("deposited", roundMoney(deposited));
                m.put("entries", entries);
                out.add(m);
            });
            return out;
        });
    }

    private double feeAdvanceBalance(String schoolId, String regNo) {
        double balance = 0.0;
        for (Finance row : financeRepository.findBySchoolIdAndRegNo(schoolId, regNo)) {
            if (Finance.TYPE_FEE_ADVANCE.equals(row.getRecordType())) balance += nz(row.getAmount());
        }
        return roundMoney(balance);
    }

    private void saveFeeAdvanceEntry(String schoolId, Student student, String monthKey, double signedAmount,
                                     String kind, String note, String isoDate) {
        Finance row = new Finance();
        row.setSchoolId(schoolId);
        row.setRecordType(Finance.TYPE_FEE_ADVANCE);
        row.setRegNo(student.getRegNo());
        row.setStudentName(student.getFullName());
        row.setStudentClass(student.getStudentClass());
        row.setSection(student.getSection());
        row.setGuardianName(student.getGuardianName());
        row.setMonthKey(monthKey);
        row.setAmount(roundMoney(signedAmount));
        row.setPaymentStatus(kind);
        String text = note == null ? "" : note.trim();
        row.setReason(text.length() > 250 ? text.substring(0, 250) : text);
        applyPaymentDate(row, isoDate);
        financeRepository.save(row);
    }

    /** Pays whatever is still open on this bill from the student's advance, as far as it reaches. */
    private void applyFeeAdvance(Finance bill) {
        double open = roundMoney(nz(bill.getRemainingBalance()));
        if (open < 0.01) return;
        double use = roundMoney(Math.min(open, feeAdvanceBalance(bill.getSchoolId(), bill.getRegNo())));
        if (use < 0.01) return;
        Student student = findStudentInSchool(bill.getRegNo(), bill.getSchoolId());
        if (student == null) return;

        saveFeeAdvanceEntry(bill.getSchoolId(), student, bill.getMonthKey(), -use, ADVANCE_USED, "", null);
        bill.setPaidAmount(nz(bill.getPaidAmount()) + use);
        applyPaymentDate(bill, null);
        bill.calculateNetPayable();
        settleCoveredFineRecords(bill, bill.getSchoolId());
        financeRepository.save(bill);
        refreshPromotionCarrySnapshot(bill.getSchoolId(), bill.getRegNo(), bill.getMonthKey(),
                nz(bill.getRemainingBalance()));
    }

    /**
     * A voucher that was paid from the advance and is then edited DOWN no longer
     * needs all of that money: the part this edit freed goes back to the advance
     * (never more than the bill took from it).
     */
    private void returnUnneededFeeAdvance(Finance bill, double overpaidBefore) {
        double freed = Math.max(0.0, nz(bill.getPaidAmount()) - nz(bill.getNetPayable())) - overpaidBefore;
        if (freed < 0.01) return;
        double taken = 0.0;
        for (Finance row : financeRepository.findBySchoolIdAndRegNo(bill.getSchoolId(), bill.getRegNo())) {
            if (Finance.TYPE_FEE_ADVANCE.equals(row.getRecordType())
                    && !ADVANCE_DEPOSIT.equals(row.getPaymentStatus())
                    && Objects.equals(row.getMonthKey(), bill.getMonthKey())) {
                taken -= nz(row.getAmount());
            }
        }
        double giveBack = roundMoney(Math.min(freed, taken));
        if (giveBack < 0.01) return;
        Student student = findStudentInSchool(bill.getRegNo(), bill.getSchoolId());
        if (student == null) return;

        saveFeeAdvanceEntry(bill.getSchoolId(), student, bill.getMonthKey(), giveBack, ADVANCE_RETURNED,
                "Voucher edited", null);
        bill.setPaidAmount(nz(bill.getPaidAmount()) - giveBack);
        bill.calculateNetPayable();
        financeRepository.save(bill);
    }

    private double roundMoney(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    // =========================================================
    // 5. INDIVIDUAL FINE SETTLEMENT (removes reason from voucher)
    // =========================================================
    @PostMapping("/pay-fine/{id}")
    public ResponseEntity<?> payIndividualFine(@PathVariable Long id,
                                                @RequestBody(required = false) Map<String, Object> payload) {
        String schoolId = payload != null ? str(payload, "schoolId") : null;
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_FINANCE);

        Optional<Finance> fineOpt = financeRepository.findById(id);
        if (fineOpt.isEmpty()) return ResponseEntity.notFound().build();

        Finance fine = fineOpt.get();
        if (!Finance.TYPE_FINE.equals(fine.getRecordType()) || !schoolId.equals(fine.getSchoolId())) {
            // Either not a fine row, or it belongs to a different school — treat as not found
            return ResponseEntity.notFound().build();
        }
        if (isFinePaid(fine)) {
            return badRequest("Already paid");
        }

        markFinePaid(fine);

        Optional<Finance> masterOpt = financeRepository.findByRegNoAndMonthKeyAndRecordTypeAndSchoolId(
                fine.getRegNo(), fine.getMonthKey(), Finance.TYPE_STUDENT_FEE, schoolId);
        if (masterOpt.isPresent()) {
            Finance master = masterOpt.get();
            removeFineFromMaster(master, fine);
            master.calculateNetPayable();
            // Keep the voucher's "paid on" date in step when settling this
            // fine is what completes the monthly bill.
            if (nz(master.getRemainingBalance()) <= 0.01) {
                applyPaymentDate(master, null);
            }
            Finance savedMaster = financeRepository.save(master);
            refreshPromotionCarrySnapshot(
                    schoolId, fine.getRegNo(), fine.getMonthKey(), nz(savedMaster.getRemainingBalance()));
        }

        return ResponseEntity.ok(fine);
    }

    private void markFinePaid(Finance fr) {
        fr.setPaymentStatus("Paid");
        fr.stampPayNow();
        financeRepository.save(fr);
    }

    /**
     * Keeps the promotion carry marker aligned with backend payments so a
     * later voucher generation remains correct after a browser refresh.
     */
    private void refreshPromotionCarrySnapshot(String schoolId,
                                               String regNo,
                                               String monthKey,
                                               double remainingBalance) {
        for (Finance row : financeRepository.findByRecordTypeAndSchoolIdOrderByCreatedAtAsc(
                Finance.TYPE_VOUCHER, schoolId)) {
            if (isBlank(row.getPayloadJson())) continue;
            try {
                JsonNode parsed = objectMapper.readTree(row.getPayloadJson());
                if (!parsed.isObject()
                        || !regNo.equals(parsed.path("studentId").asText())
                        || !monthKey.equals(parsed.path("monthKey").asText())) {
                    continue;
                }
                JsonNode rawSnapshot = parsed.get("snapshot");
                if (rawSnapshot == null || !rawSnapshot.isObject()
                        || !rawSnapshot.path("promotionCarryTracking").asBoolean(false)) {
                    continue;
                }
                com.fasterxml.jackson.databind.node.ObjectNode snapshot =
                        (com.fasterxml.jackson.databind.node.ObjectNode) rawSnapshot;
                snapshot.put("promotionCarryAmount", remainingBalance);
                snapshot.put("promotionCarryAt", LocalDateTime.now().toString());
                row.setPayloadJson(objectMapper.writeValueAsString(parsed));
                financeRepository.save(row);
            } catch (Exception ignored) {
                // A legacy voucher payload should never block a payment.
            }
        }
    }

    private boolean isFinePaid(Finance fine) {
        return fine != null
                && ("Paid".equalsIgnoreCase(fine.getPaymentStatus())
                    || "Settled".equalsIgnoreCase(fine.getPaymentStatus()));
    }

    /**
     * Settles individual fine rows when the student's monthly paid amount
     * covers the fee plus those fines. This keeps the typed master ledger and
     * the individual FINE rows consistent. It is called both after a payment
     * and while reading status, so old inconsistent rows repair themselves on
     * the next fee-table refresh.
     */
    private boolean settleCoveredFineRecords(Finance master, String schoolId) {
        if (master == null
                || !Finance.TYPE_STUDENT_FEE.equals(master.getRecordType())
                || nz(master.getFineAmount()) <= 0.01) {
            return false;
        }

        // BUGFIX — netPayable is now driven by totalFineCharged (the
        // permanent fine total), not fineAmount (the shrinking unpaid
        // portion) — see Finance#calculateNetPayable — so "fee amount minus
        // fines" here must subtract totalFineCharged too, or this would
        // overstate the base fee and mis-settle which individual fine rows
        // count as covered.
        double feesWithoutFines = Math.max(0.0,
                nz(master.getNetPayable()) - nz(master.getTotalFineCharged()));
        double coveredForFines = nz(master.getPaidAmount()) - feesWithoutFines;
        if (coveredForFines <= 0.01) {
            return false;
        }

        List<Finance> allFines = financeRepository
                .findByRegNoAndMonthKeyAndRecordTypeAndSchoolIdOrderByCreatedAtDesc(
                        master.getRegNo(),
                        master.getMonthKey(),
                        Finance.TYPE_FINE,
                        schoolId)
                ;
        if (allFines.isEmpty()) {
            return false;
        }

        boolean changed = false;
        double unpaidFineTotal = 0.0;
        List<String> unpaidFineReasons = new ArrayList<>();

        for (Finance fine : allFines) {
            boolean finePaid = isFinePaid(fine);
            double fineAmount = nz(fine.getAmount());

            if (!finePaid && coveredForFines + 0.01 >= fineAmount) {
                markFinePaid(fine);
                finePaid = true;
                coveredForFines -= fineAmount;
                changed = true;
            }

            if (!finePaid) {
                unpaidFineTotal += fineAmount;
                if (!isBlank(fine.getReason())) {
                    unpaidFineReasons.add(fine.getReason());
                }
            }
        }

        String rebuiltReason = unpaidFineReasons.isEmpty()
                ? null
                : String.join(", ", unpaidFineReasons);
        if (Math.abs(nz(master.getFineAmount()) - unpaidFineTotal) > 0.01
                || !Objects.equals(master.getFineReason(), rebuiltReason)) {
            master.setFineAmount(unpaidFineTotal);
            master.setFineReason(rebuiltReason);
            changed = true;
        }

        if (changed) {
            master.calculateNetPayable();
            financeRepository.save(master);
        }
        return changed;
    }

    private void removeFineFromMaster(Finance master, Finance fine) {
        master.setFineAmount(Math.max(0, nz(master.getFineAmount()) - nz(fine.getAmount())));
        // BUGFIX — "Collected/Pending don't move after paying a fine on its
        // own": this individual settlement is real cash actually collected
        // from the student, exactly like a general bill payment — so it now
        // increases paidAmount the same way processPayment() does. This is
        // what makes Pending (remainingBalance = netPayable - paidAmount)
        // correctly drop by the fine amount, and Collected (paidAmount,
        // summed on the Dashboard/Manage Finance) correctly rise by it, even
        // though Expected/netPayable (driven by totalFineCharged, never
        // reduced here) stays exactly where it was.
        master.setPaidAmount(nz(master.getPaidAmount()) + nz(fine.getAmount()));
        // Same fix as processPayment() above — this is real cash collected
        // right now too, so it must move the master's "last paid" date the
        // same way, or Reports will still misdate this money.
        master.setLastTransactionDate(new Date());
        if (master.getFineReason() != null && fine.getReason() != null) {
            String updated = master.getFineReason().replace(fine.getReason(), "")
                    .replaceAll(",\\s*,", ",")
                    .replaceAll("^,\\s*|\\s*,\\s*$", "");
            master.setFineReason(updated.isEmpty() ? null : updated);
        }
    }

    // =========================================================
    // 6. FINE DETAILS (full history for a student's month)
    // =========================================================
    @GetMapping("/fine-details/{regNo}/{monthKey}")
    public ResponseEntity<?> getFineDetails(@PathVariable String regNo,
                                             @PathVariable String monthKey,
                                             @RequestParam String schoolId) {
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        // BUGFIX — see the identical fix on /status-all above: blanking this
        // out for a dropped student erased their already-paid fine history
        // from the Dashboard's "Student Late/Other Fines" boxes the instant
        // they were deleted. A fine that was genuinely charged/paid stays
        // visible regardless of the student's current roster status.
        List<Finance> fines = financeRepository.findByRegNoAndMonthKeyAndRecordTypeAndSchoolIdOrderByCreatedAtDesc(
                regNo, monthKey, Finance.TYPE_FINE, schoolId);
        return ResponseEntity.ok(fines);
    }

    // =========================================================
    // 6b. FINE DETAILS FOR EVERY STUDENT IN A MONTH (bulk — added so the
    //     frontend's Fine Records page can stop calling /fine-details
    //     once PER STUDENT (N requests) and instead make ONE request that
    //     returns every fine row for the whole school+month; the frontend
    //     then groups them by regNo itself. Purely additive: existing
    //     single-student /fine-details/{regNo}/{monthKey} above is
    //     untouched and still used everywhere it already was (e.g. the
    //     per-student fine ledger view), so nothing that currently works
    //     changes behavior.
    // =========================================================
    @GetMapping("/fine-details-all/{monthKey}")
    public ResponseEntity<?> getAllFineDetailsForMonth(@PathVariable String monthKey,
                                                        @RequestParam String schoolId) {
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        // Same table/columns as the single-student version above, just
        // scoped by month+school instead of by regNo — one query instead
        // of one-per-student. Same "never hide a dropped student's already-
        // charged/paid fine history" rule applies here too, since this is
        // the same underlying data.
        return cachedJson(schoolId, "fin-fine-details-all|" + monthKey,
                () -> financeRepository.findByMonthKeyAndRecordTypeAndSchoolId(
                        monthKey, Finance.TYPE_FINE, schoolId));
    }

    // =========================================================
    // 7. SALARY PAYMENT (settles any pending advances + security deposit)
    // =========================================================
    @PostMapping("/salary/pay")
    @Transactional
    public ResponseEntity<?> paySalary(@RequestBody Map<String, Object> payload) {
        try {
            String schoolId = str(payload, "schoolId");
            String staffId = str(payload, "staffId");
            String monthKey = str(payload, "monthKey");
            double bonus = doubleOr(payload, "bonus", 0);
            // Optional: how much cash is actually being handed over right
            // now. Omit it (the existing frontend does) to settle the full
            // remaining balance in one go; pass it explicitly to record a
            // partial salary payment.
            Double amountPaidInput = doubleOrNull(payload, "amountPaid");

            if (isBlank(schoolId)) return badRequest("schoolId is required.");
            planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_FINANCE);
            if (isBlank(staffId) || isBlank(monthKey)) return badRequest("staffId and monthKey are required.");

            Staff staff = staffRepository.findByStaffIdAndSchoolId(staffId, schoolId).orElse(null);
            if (staff == null) return badRequest("Staff not found.");
            // Deactivated (archived) staff are removed from payroll entirely.
            if (Boolean.TRUE.equals(staff.getArchived())) {
                return badRequest("This staff member is deactivated and cannot be paid or given an advance.");
            }

            Optional<Finance> existingSalary =
                    financeRepository.findByStaffIdAndMonthKeyAndRecordTypeAndSchoolId(
                            staffId, monthKey, Finance.TYPE_SALARY, schoolId);
            if (existingSalary.isPresent()) {
                return badRequest("Salary for this month has already been paid.");
            }

            double baseSalary = staff.getSalary();

            // ---- "checks for existing Fines and Advances for that staff
            // member in that month" before processing the payment ----

            // FINES: sum whatever's already recorded in the STAFF_FINE list
            // for this staff member this month, and use whichever is larger
            // of that and the value the client sent. This way an existing,
            // on-file fine can never be silently dropped just because the
            // client didn't resend it, but the admin can still key in a
            // fresh fine at payment time that isn't saved as a STAFF_FINE
            // row yet.
            double existingFineTotal = computeExistingStaffFineTotal(staffId, monthKey, schoolId);
            double fine = Math.max(doubleOr(payload, "fine", 0), existingFineTotal);

            // ADVANCES: settle every advance still outstanding for this
            // staff member, not only ones tagged with this exact monthKey.
            // An advance taken earlier (e.g. mid-cycle, or a month whose
            // salary ended up being paid late) must still be picked up here
            // — this is what was leaving advances stuck un-settled and
            // showing "Pending" even after the staff member's salary had
            // been paid in full.
            List<Finance> pendingAdvances = financeRepository.findByStaffIdAndRecordTypeAndSchoolIdAndPaymentStatus(
                    staffId, Finance.TYPE_ADVANCE, schoolId, "Advance");
            double advanceDeducted = 0.0;
            for (Finance adv : pendingAdvances) {
                advanceDeducted += nz(adv.getAmount());
                adv.setPaymentStatus("Settled");
                financeRepository.save(adv);
            }

            // Collect this month's security deposit installment, if any is still owed
            double securityDeducted = 0.0;
            double securityTotal = staff.getSecurityTotal();
            double securityCollected = staff.getSecurityCollected();
            if (securityTotal > 0 && securityCollected < securityTotal) {
                securityDeducted = Math.min(staff.getSecurityMonthly(), securityTotal - securityCollected);
                staff.setSecurityCollected(securityCollected + securityDeducted);
                staffRepository.save(staff);
            }

            // ARREARS: any earlier month that was only partly paid still has a
            // pending balance. Roll it into THIS month's Total Due (once) and
            // flag the old record so it is never carried a second time.
            double arrears = 0.0;
            for (Finance prev : financeRepository.findByRecordTypeAndSchoolIdOrderByCreatedAtAsc(
                    Finance.TYPE_SALARY, schoolId)) {
                if (!staffId.equals(prev.getStaffId())) continue;
                if (prev.getMonthKey() == null || prev.getMonthKey().compareTo(monthKey) >= 0) continue;
                if (Boolean.TRUE.equals(prev.getCarriedForward())) continue;
                double pend = nz(prev.getPendingAmount());
                if (pend > 0.01) {
                    arrears += pend;
                    prev.setCarriedForward(true);
                    financeRepository.save(prev);
                }
            }

            // Total Due = Gross Salary (base + bonus) - Fine - security withheld + carried-over arrears.
            double totalDue = Math.max(0.0, baseSalary + bonus - fine - securityDeducted + arrears);

            // Current payment: cash disbursed in THIS transaction only —
            // the advance is NOT re-paid here, it's already in the staff
            // member's hands and gets folded into Paid Amount below.
            // Defaults to "pay off whatever's left after the advance" so
            // the normal pay-in-full flow needs no extra input; an explicit
            // amountPaid records a partial payment instead.
            double netPaid = (amountPaidInput != null)
                    ? amountPaidInput
                    : Math.max(0.0, totalDue - advanceDeducted);

            if (amountPaidInput != null) {
                if (amountPaidInput < 0) return badRequest("Amount to pay cannot be negative.");
                double maxPayable = Math.max(0.0, totalDue - advanceDeducted);
                if (amountPaidInput > maxPayable + 0.01) {
                    return badRequest("Amount exceeds the payable balance (" + Math.round(maxPayable) + ").");
                }
            }

            Finance record = new Finance();
            record.setSchoolId(schoolId);
            record.setRecordType(Finance.TYPE_SALARY);
            record.setStaffId(staffId);
            record.setMonthKey(monthKey);
            record.setBaseSalary(baseSalary);
            record.setBonus(bonus);
            record.setFines(fine);
            record.setSecurityDeducted(securityDeducted);
            record.setAdvanceDeducted(advanceDeducted);
            record.setArrears(arrears);
            record.setNetPaid(netPaid);
            record.setPaymentDate(LocalDateTime.now());

            // Paid Amount = Advance + New Payment; status becomes "Paid"
            // only once Paid Amount >= Total Due (Salary - Fine), otherwise
            // it stays "Pending" — see Finance#calculateSalaryDue().
            record.calculateSalaryDue();

            return ResponseEntity.ok(financeRepository.save(record));
        } catch (com.softschool.backend.exception.PlanEnforcementException e) {
            throw e; // handled by PlanEnforcementExceptionHandler with its own user-facing message
        } catch (IllegalArgumentException e) {
            return badRequest("Invalid request data.");
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(FinanceController.class).error("Finance request failed", e);
            return badRequest("Could not process this request.");
        }
    }

    /**
     * Sums the STAFF_FINE bulk-list entries (recordType = STAFF_FINE, saved
     * via PUT /staff-fines) that belong to this staff member and month.
     * Each entry is stored as raw JSON in payloadJson (see Finance.java's
     * docs on the "bulk list" record types), so this reads staffId/id,
     * monthKey and amount back out of that JSON rather than a real column.
     * Used by paySalary() to make sure a fine that's already on file always
     * counts against Total Due, even if the client didn't resend it.
     */
    private double computeExistingStaffFineTotal(String staffId, String monthKey, String schoolId) {
        double total = 0.0;
        for (Finance row : financeRepository.findByRecordTypeAndSchoolIdOrderByCreatedAtAsc(
                Finance.TYPE_STAFF_FINE, schoolId)) {
            try {
                JsonNode node = objectMapper.readTree(row.getPayloadJson());
                String rowStaffId = node.hasNonNull("staffId") ? node.get("staffId").asText()
                        : (node.hasNonNull("id") ? node.get("id").asText() : null);
                String rowMonthKey = node.hasNonNull("monthKey") ? node.get("monthKey").asText() : null;
                if (staffId.equals(rowStaffId) && (rowMonthKey == null || monthKey.equals(rowMonthKey))) {
                    total += node.hasNonNull("amount") ? node.get("amount").asDouble() : 0.0;
                }
            } catch (Exception ignored) {
                // skip a row that isn't valid/expected JSON rather than failing the whole lookup
            }
        }
        return total;
    }

    // =========================================================
    // 8. SALARY ADVANCE
    // =========================================================
    @PostMapping("/salary/advance")
    public ResponseEntity<?> payAdvance(@RequestBody Map<String, Object> payload) {
        try {
            String schoolId = str(payload, "schoolId");
            String staffId = str(payload, "staffId");
            String monthKey = str(payload, "monthKey");
            Double amount = doubleOrNull(payload, "amount");

            if (isBlank(schoolId)) return badRequest("schoolId is required.");
            planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_FINANCE);
            if (isBlank(staffId) || isBlank(monthKey) || amount == null) {
                return badRequest("staffId, monthKey and amount are required.");
            }

            Staff staff = staffRepository.findByStaffIdAndSchoolId(staffId, schoolId).orElse(null);
            if (staff == null) return badRequest("Staff not found.");
            // Deactivated (archived) staff are removed from payroll entirely.
            if (Boolean.TRUE.equals(staff.getArchived())) {
                return badRequest("This staff member is deactivated and cannot be paid or given an advance.");
            }

            Finance advance = new Finance();
            advance.setSchoolId(schoolId);
            advance.setRecordType(Finance.TYPE_ADVANCE);
            advance.setStaffId(staffId);
            advance.setMonthKey(monthKey);
            advance.setAmount(amount);
            advance.setPaymentStatus("Advance");
            advance.stampApplyNow();

            return ResponseEntity.ok(financeRepository.save(advance));
        } catch (com.softschool.backend.exception.PlanEnforcementException e) {
            throw e; // handled by PlanEnforcementExceptionHandler with its own user-facing message
        } catch (IllegalArgumentException e) {
            return badRequest("Invalid request data.");
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(FinanceController.class).error("Finance request failed", e);
            return badRequest("Could not process this request.");
        }
    }

    // =========================================================
    // 9. SALARY STATUS CHECK (has this staff member been paid this month?)
    // =========================================================
    @GetMapping("/salary/status/{staffId}/{monthKey}")
    public ResponseEntity<?> getSalaryStatus(@PathVariable String staffId,
                                              @PathVariable String monthKey,
                                              @RequestParam String schoolId) {
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        Optional<Finance> record = financeRepository.findByStaffIdAndMonthKeyAndRecordTypeAndSchoolId(
                staffId, monthKey, Finance.TYPE_SALARY, schoolId);
        // A SALARY row can exist with "Pending" status if Paid Amount hasn't
        // caught up to Total Due yet — only "Paid" actually means paid.
        boolean paid = record.isPresent() && "Paid".equalsIgnoreCase(record.get().getPaymentStatus());
        return ResponseEntity.ok(Map.of("paid", paid));
    }

    /**
     * Authoritative salary history for the finance page. Staff profiles do not
     * own salaryHistory; completed payments are stored as Finance SALARY rows.
     * Returning the rows in one request lets the frontend show every current
     * staff member as Pending or Paid for the selected month.
     */
    @GetMapping("/salary/records")
    public ResponseEntity<?> getSalaryRecords(@RequestParam String schoolId) {
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        return cachedJson(schoolId, "fin-salary-records",
                () -> financeRepository.findByRecordTypeAndSchoolIdOrderByCreatedAtAsc(
                        Finance.TYPE_SALARY, schoolId));
    }

    // =========================================================
    // 9b. DROPOUT STAFF — lifetime paid-salary/bonus/advance snapshot for
    //     staff members who have since been deleted (see
    //     StaffController#delete(), which archives a DropoutStaffRecord
    //     right before wiping that staff member's Finance rows).
    //
    //     `total` is a lifetime figure, not scoped to any month — the
    //     frontend dashboard (main.js's calculateFinancials) folds it into
    //     the CURRENT month's Net Expenses only, since there's no honest
    //     way to say which past month it "belongs" to.
    // =========================================================
    @GetMapping("/dropout-staff")
    public ResponseEntity<?> getDropoutStaffSalaries(@RequestParam String schoolId) {
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        List<DropoutStaffRecord> records =
                dropoutStaffRecordRepository.findBySchoolIdOrderByDeletedAtDesc(schoolId);
        double total = records.stream().mapToDouble(r -> nz(r.getTotal())).sum();

        // FEATURE — "deleting a staff member removes their fine from the
        // dashboard's Staff Fine total": the STAFF_FINE bulk-list rows for
        // a deleted staff member are wiped by StaffController#delete() (see
        // its docs), but their fine total was captured into this same
        // archive first (see archiveDropoutStaffSnapshot()) — surface it
        // here too so main.js's dashboard can keep counting it after the
        // staff member is gone, the same way it already does for `total`.
        double finesTotal = records.stream().mapToDouble(r -> nz(r.getFinesTotal())).sum();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", total);
        result.put("finesTotal", finesTotal);
        result.put("records", records);
        return ResponseEntity.ok(result);
    }

    // =========================================================
    // 10. BULK LISTS — custom fees, staff bonuses, staff fines, expenses,
    //     staff advances (bulk), vouchers.
    //
    // manage-finance.js treats each of these as one flat array per school:
    //   GET  <path>?schoolId=X        -> the whole array
    //   PUT  <path> {items:[...], schoolId} -> replaces the whole array
    // See Finance.java's payloadJson docs for why these are stored as raw
    // JSON rows rather than typed columns.
    // =========================================================
    @GetMapping("/custom-fees")
    public ResponseEntity<?> getCustomFees(@RequestParam String schoolId) {
        return bulkGet(Finance.TYPE_CUSTOM_FEE, schoolId);
    }

    @PutMapping("/custom-fees")
    @Transactional
    public ResponseEntity<?> saveCustomFees(@RequestBody Map<String, Object> payload) {
        // Settings > WhatsApp "Fee Paid": the whole list is saved at once, so compare it with the saved one
        // to see which records were marked as paid just now.
        String schoolId = str(payload, "schoolId");
        boolean tell = !isBlank(schoolId) && whatsAppService.wantsPayment(schoolId);
        Set<String> unpaid = tell ? customFeeRecords(bulkList(Finance.TYPE_CUSTOM_FEE, schoolId), false).keySet() : Set.of();

        ResponseEntity<?> response = bulkSave(Finance.TYPE_CUSTOM_FEE, payload);
        if (tell && response.getStatusCode().is2xxSuccessful()) {
            customFeeRecords(payload.get("items"), true).forEach((key, r) -> {
                if (unpaid.contains(key)) {
                    whatsAppService.notifyCustomFeePaid(schoolId, r[0], r[1], r[2], Double.parseDouble(r[3]));
                }
            });
        }
        return response;
    }

    /** Custom fee records that are (or are not) paid: "feeId|studentId" -> { studentId, feeId, fee name, amount }. */
    private Map<String, String[]> customFeeRecords(Object fees, boolean paid) {
        Map<String, String[]> out = new LinkedHashMap<>();
        JsonNode list = objectMapper.valueToTree(fees);
        for (JsonNode fee : list) {
            String feeId = fee.path("id").asText("");
            for (JsonNode rec : fee.path("records")) {
                String studentId = rec.path("studentId").asText("");
                if (feeId.isEmpty() || studentId.isEmpty() || rec.path("paid").asBoolean(false) != paid) continue;
                out.put(feeId + "|" + studentId, new String[]{
                        studentId, feeId, fee.path("feeName").asText(""), String.valueOf(fee.path("amount").asDouble(0))});
            }
        }
        return out;
    }

    @GetMapping("/staff-bonus")
    public ResponseEntity<?> getStaffBonus(@RequestParam String schoolId) {
        return bulkGet(Finance.TYPE_STAFF_BONUS, schoolId);
    }

    @PutMapping("/staff-bonus")
    @Transactional
    public ResponseEntity<?> saveStaffBonus(@RequestBody Map<String, Object> payload) {
        ResponseEntity<?> response = bulkSave(Finance.TYPE_STAFF_BONUS, payload);
        if (response.getStatusCode().is2xxSuccessful()) {
            Object items = payload.get("items");
            if (items instanceof List<?>) {
                syncSalaryRecordsWithBonuses(
                        (List<?>) items, str(payload, "schoolId"));
            }
        }
        return response;
    }

    @GetMapping("/staff-fines")
    public ResponseEntity<?> getStaffFines(@RequestParam String schoolId) {
        return bulkGet(Finance.TYPE_STAFF_FINE, schoolId);
    }

    @PutMapping("/staff-fines")
    @Transactional
    public ResponseEntity<?> saveStaffFines(@RequestBody Map<String, Object> payload) {
        return bulkSave(Finance.TYPE_STAFF_FINE, payload);
    }

    @GetMapping("/expenses")
    public ResponseEntity<?> getExpenses(@RequestParam String schoolId) {
        return bulkGet(Finance.TYPE_EXPENSE, schoolId);
    }

    @PutMapping("/expenses")
    @Transactional
    public ResponseEntity<?> saveExpenses(@RequestBody Map<String, Object> payload) {
        return bulkSave(Finance.TYPE_EXPENSE, payload);
    }

    @GetMapping("/other-income")
    public ResponseEntity<?> getOtherIncome(@RequestParam String schoolId) {
        return bulkGet(Finance.TYPE_OTHER_INCOME, schoolId);
    }

    @PutMapping("/other-income")
    @Transactional
    public ResponseEntity<?> saveOtherIncome(@RequestBody Map<String, Object> payload) {
        return bulkSave(Finance.TYPE_OTHER_INCOME, payload);
    }

    @GetMapping("/vouchers")
    public ResponseEntity<?> getVouchers(@RequestParam String schoolId) {
        return bulkGet(Finance.TYPE_VOUCHER, schoolId);
    }

    @PutMapping("/vouchers")
    @Transactional
    public ResponseEntity<?> saveVouchers(@RequestBody Map<String, Object> payload) {
        return bulkSave(Finance.TYPE_VOUCHER, payload);
    }

    // =========================================================
    // FAMILY VOUCHER PRINT TRACKING
    // =========================================================
    /**
     * Called when the user presses Print in the Print Vouchers flow (a single
     * student, a class, or all classes). The frontend sends every Family
     * Voucher it is about to print — one entry per family: { familyKey,
     * regNos }. For each family, this checks whether it has already been
     * marked "Printed" for monthKey:
     *   - not printed yet  -> marked Printed now, returned in "toPrint"
     *   - already printed  -> returned in "skipped" (the frontend leaves it
     *                         out of the print job, saving the wasted pages)
     * Pass force=true to deliberately reprint: nothing is skipped and the
     * family's printCount is incremented.
     *
     * Check + mark happen together in one transaction, so two people pressing
     * Print at the same time can't both get the same family in "toPrint".
     */
    @PostMapping("/voucher-print")
    @Transactional
    public ResponseEntity<?> markVouchersPrinted(@RequestBody Map<String, Object> payload) {
        String schoolId = str(payload, "schoolId");
        String monthKey = str(payload, "monthKey");
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_FINANCE);
        if (isBlank(monthKey)) return badRequest("monthKey is required.");
        if (!(payload.get("families") instanceof List)) return badRequest("families array is required.");
        boolean force = Boolean.parseBoolean(str(payload, "force"));
        long printedAtMs = longOrZero(payload.get("printedAt"));
        if (printedAtMs <= 0L) printedAtMs = System.currentTimeMillis();

        // family key -> already-printed row for this month
        Map<String, Finance> printedRows = new HashMap<>();
        for (Finance row : financeRepository.findByMonthKeyAndRecordTypeAndSchoolId(
                monthKey, Finance.TYPE_VOUCHER_PRINT, schoolId)) {
            if (!isBlank(row.getGuardianName())) printedRows.put(row.getGuardianName(), row);
        }

        List<String> toPrint = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        for (Object item : (List<?>) payload.get("families")) {
            if (!(item instanceof Map)) continue;
            Map<?, ?> fam = (Map<?, ?>) item;
            Object rawKeyObj = fam.get("familyKey");
            String rawKey = rawKeyObj != null ? rawKeyObj.toString() : null;
            if (isBlank(rawKey)) continue;
            String key = rawKey.trim().toLowerCase(Locale.ROOT);
            if (!seen.add(key)) continue; // same family listed twice in one request

            Finance row = printedRows.get(key);

            // A voucher generated for one of this family's children AFTER the
            // family was last printed means the printed copy is out of date
            // (e.g. a sibling's voucher was generated later), so the "already
            // printed" skip must NOT apply — it prints again and is re-marked.
            // Both timestamps come from the browser's clock (voucher
            // generatedAt vs. the printedAt sent with the print request), so
            // they're directly comparable.
            boolean regeneratedAfterPrint = false;
            if (row != null) {
                long latestVoucherAt = longOrZero(fam.get("latestVoucherAt"));
                long lastPrintedAt = 0L;
                try {
                    lastPrintedAt = objectMapper.readTree(row.getPayloadJson()).path("printedAtMs").asLong(0L);
                } catch (Exception ignored) { /* fall through to the DB timestamp */ }
                if (lastPrintedAt == 0L && row.getLastTransactionDate() != null) {
                    lastPrintedAt = row.getLastTransactionDate().getTime();
                }
                regeneratedAfterPrint = latestVoucherAt > lastPrintedAt;
            }

            if (row != null && !force && !regeneratedAfterPrint) {
                skipped.add(rawKey);
                continue;
            }

            int printCount = 1;
            if (row == null) {
                row = new Finance();
                row.setSchoolId(schoolId);
                row.setRecordType(Finance.TYPE_VOUCHER_PRINT);
                row.setMonthKey(monthKey);
                row.setGuardianName(key);
                printedRows.put(key, row);
            } else {
                try {
                    JsonNode old = objectMapper.readTree(row.getPayloadJson());
                    printCount = old.path("printCount").asInt(1) + 1;
                } catch (Exception ignored) {
                    printCount = 2;
                }
            }

            com.fasterxml.jackson.databind.node.ObjectNode json = objectMapper.createObjectNode();
            json.put("familyKey", key);
            com.fasterxml.jackson.databind.node.ArrayNode regNos = json.putArray("regNos");
            if (fam.get("regNos") instanceof List) {
                for (Object r : (List<?>) fam.get("regNos")) {
                    if (r != null) regNos.add(r.toString());
                }
            }
            json.put("printCount", printCount);
            json.put("printedAtMs", printedAtMs);
            json.put("lastPrintedAt", LocalDateTime.now().toString());
            try {
                row.setPayloadJson(objectMapper.writeValueAsString(json));
            } catch (Exception e) {
                row.setPayloadJson(null);
            }

            row.setPaymentStatus("Printed");
            row.stampPayNow();
            row.setLastTransactionDate(new Date());
            financeRepository.save(row);
            toPrint.add(rawKey);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("monthKey", monthKey);
        result.put("toPrint", toPrint);
        result.put("skipped", skipped);
        return ResponseEntity.ok(result);
    }

    /**
     * Clears "Printed" marks for a month so those Family Vouchers print again.
     * Used when the user cancels the browser print box (the marks were saved
     * the moment Print was pressed), from the "Reset print status" button in
     * the Print Vouchers modal, and automatically on "Move to Next Month".
     * familyKeys omitted/empty -> every family for that month is reset.
     */
    @PostMapping("/voucher-print-reset")
    @Transactional
    public ResponseEntity<?> resetVoucherPrintStatus(@RequestBody Map<String, Object> payload) {
        String schoolId = str(payload, "schoolId");
        String monthKey = str(payload, "monthKey");
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_FINANCE);
        if (isBlank(monthKey)) return badRequest("monthKey is required.");

        Set<String> onlyKeys = new HashSet<>();
        if (payload.get("familyKeys") instanceof List) {
            for (Object k : (List<?>) payload.get("familyKeys")) {
                if (k != null && !isBlank(k.toString())) {
                    onlyKeys.add(k.toString().trim().toLowerCase(Locale.ROOT));
                }
            }
        }

        List<Finance> toDelete = new ArrayList<>();
        for (Finance row : financeRepository.findByMonthKeyAndRecordTypeAndSchoolId(
                monthKey, Finance.TYPE_VOUCHER_PRINT, schoolId)) {
            if (onlyKeys.isEmpty() || onlyKeys.contains(row.getGuardianName())) toDelete.add(row);
        }
        financeRepository.deleteAll(toDelete);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("monthKey", monthKey);
        result.put("reset", toDelete.size());
        return ResponseEntity.ok(result);
    }

    private long longOrZero(Object v) {
        if (v == null) return 0L;
        try {
            return (long) Double.parseDouble(v.toString());
        } catch (Exception e) {
            return 0L;
        }
    }

    /** Family IDs already marked Printed for a month (read-only, always live). */
    @GetMapping("/voucher-print-status")
    public ResponseEntity<?> getVoucherPrintStatus(@RequestParam String schoolId,
                                                    @RequestParam String monthKey) {
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        if (isBlank(monthKey)) return badRequest("monthKey is required.");
        List<String> printed = new ArrayList<>();
        for (Finance row : financeRepository.findByMonthKeyAndRecordTypeAndSchoolId(
                monthKey, Finance.TYPE_VOUCHER_PRINT, schoolId)) {
            if (!isBlank(row.getGuardianName())) printed.add(row.getGuardianName());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("monthKey", monthKey);
        result.put("printedFamilies", printed);
        return ResponseEntity.ok(result);
    }

    // =========================================================
    // LATE FINE WAIVER — "Fine Waived Off" in the Pay Bill screen
    // =========================================================
    /**
     * FEATURE — lets the admin waive a student's late fine for a month while
     * taking a payment.
     *
     * The late fine is derived on the frontend (manage-finance.js's
     * computeFeeBreakdown / isPastDue) and is NOT part of the STUDENT_FEE
     * ledger row, so waiving it never changes netPayable / paidAmount /
     * remainingBalance here. What it needs is a durable flag the frontend can
     * read back on any device: one LATE_FINE_WAIVER row per
     * (schoolId, regNo, monthKey). GET /late-fine-waivers/{monthKey} returns
     * those rows and the frontend stops adding the late fine for them.
     *
     * Idempotent: waiving the same student+month again updates the existing
     * row (amount / reason) instead of creating a duplicate.
     */
    @PostMapping("/waive-late-fine")
    @Transactional
    public ResponseEntity<?> waiveLateFine(@RequestBody Map<String, Object> payload) {
        String schoolId = str(payload, "schoolId");
        String regNo = str(payload, "regNo");
        String monthKey = str(payload, "monthKey");
        String reason = str(payload, "reason");
        Double amount = doubleOrNull(payload, "amount");

        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_FINANCE);
        if (isBlank(regNo) || isBlank(monthKey)) {
            return badRequest("regNo and monthKey are required.");
        }

        Student student = findStudentInSchool(regNo, schoolId);
        if (student == null) {
            return badRequest("Student not found.");
        }
        String studentRegNo = student.getRegNo();

        Finance row = financeRepository.findByRegNoAndMonthKeyAndRecordTypeAndSchoolId(
                studentRegNo, monthKey, Finance.TYPE_LATE_FINE_WAIVER, schoolId).orElse(null);
        if (row == null) {
            row = new Finance();
            row.setSchoolId(schoolId);
            row.setRecordType(Finance.TYPE_LATE_FINE_WAIVER);
            row.setRegNo(studentRegNo);
            row.setMonthKey(monthKey);
            row.stampApplyNow();
        }
        row.setStudentName(student.getFullName());
        row.setStudentClass(student.getStudentClass());
        row.setSection(student.getSection());
        row.setGuardianName(student.getGuardianName());
        row.setAmount(amount != null && amount > 0 ? amount : 0.0);
        row.setReason(isBlank(reason) ? "" : reason.trim());
        row.setPaymentStatus("Waived");
        row.stampPayNow();
        row.setLastTransactionDate(new Date());
        financeRepository.save(row);

        return ResponseEntity.ok(lateFineWaiverView(row));
    }

    /** Undo a waiver — the late fine is charged again. Safe to call when none exists. */
    @DeleteMapping("/waive-late-fine/{regNo}/{monthKey}")
    @Transactional
    public ResponseEntity<?> undoLateFineWaiver(@PathVariable String regNo,
                                                @PathVariable String monthKey,
                                                @RequestParam String schoolId) {
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_FINANCE);

        Optional<Finance> row = financeRepository.findByRegNoAndMonthKeyAndRecordTypeAndSchoolId(
                regNo, monthKey, Finance.TYPE_LATE_FINE_WAIVER, schoolId);
        row.ifPresent(financeRepository::delete);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("regNo", regNo);
        result.put("monthKey", monthKey);
        result.put("removed", row.isPresent());
        return ResponseEntity.ok(result);
    }

    /** Every late-fine waiver recorded for a month (the frontend turns this into a regNo -> waiver map). */
    @GetMapping("/late-fine-waivers/{monthKey}")
    public ResponseEntity<?> getLateFineWaivers(@PathVariable String monthKey,
                                                @RequestParam String schoolId) {
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        return cachedJson(schoolId, "fin-late-waivers|" + monthKey, () -> {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Finance row : financeRepository.findByMonthKeyAndRecordTypeAndSchoolId(
                    monthKey, Finance.TYPE_LATE_FINE_WAIVER, schoolId)) {
                out.add(lateFineWaiverView(row));
            }
            return out;
        });
    }

    private Map<String, Object> lateFineWaiverView(Finance row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("regNo", row.getRegNo());
        m.put("monthKey", row.getMonthKey());
        m.put("amount", nz(row.getAmount()));
        m.put("reason", row.getReason() != null ? row.getReason() : "");
        m.put("payDate", row.getPayDate());
        m.put("payTime", row.getPayTime());
        m.put("date", row.getLastTransactionDate() != null
                ? row.getLastTransactionDate().toInstant().toString() : null);
        return m;
    }

    // Staff advances are a special case: real advances are already written
    // one row at a time by POST /salary/advance (TYPE_ADVANCE) and consumed
    // by paySalary()'s math above, so PUT here writes to a separate
    // TYPE_STAFF_ADVANCE_BULK bucket instead of touching those rows, and GET
    // merges both together — the frontend only reads .staffId/.amount, which
    // both shapes provide either as real columns or via payloadJson.
    @GetMapping("/staff-advances")
    public ResponseEntity<?> getStaffAdvances(@RequestParam String schoolId) {
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        List<Object> merged = new ArrayList<>();
        for (Finance adv : financeRepository.findByRecordTypeAndSchoolIdOrderByCreatedAtAsc(Finance.TYPE_ADVANCE, schoolId)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("staffId", adv.getStaffId());
            item.put("amount", adv.getAmount());
            item.put("monthKey", adv.getMonthKey());
            item.put("applyDate", adv.getApplyDate());
            item.put("applyTime", adv.getApplyTime());
            item.put("paymentStatus", adv.getPaymentStatus());
            merged.add(item);
        }
        merged.addAll(bulkList(Finance.TYPE_STAFF_ADVANCE_BULK, schoolId));
        return ResponseEntity.ok(merged);
    }

    @PutMapping("/staff-advances")
    @Transactional
    public ResponseEntity<?> saveStaffAdvances(@RequestBody Map<String, Object> payload) {
        return bulkSave(Finance.TYPE_STAFF_ADVANCE_BULK, payload);
    }

    // ---- Bulk-list helpers ----
    private List<Object> bulkList(String recordType, String schoolId) {
        List<Object> result = new ArrayList<>();
        for (Finance row : financeRepository.findByRecordTypeAndSchoolIdOrderByCreatedAtAsc(recordType, schoolId)) {
            try {
                result.add(objectMapper.readValue(row.getPayloadJson(), Object.class));
            } catch (Exception e) {
                // skip a row that somehow isn't valid JSON rather than failing the whole list
            }
        }
        return result;
    }

    private ResponseEntity<?> bulkGet(String recordType, String schoolId) {
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        return cachedJson(schoolId, "fin-bulk|" + recordType, () -> bulkList(recordType, schoolId));
    }

    /**
     * Serves the finished, gzipped JSON of a read-only finance list from the server cache. The cache key
     * carries the school's current "finance version", so any insert/update/delete of a finance row in
     * this school makes the next call rebuild it from MySQL.
     */
    private ResponseEntity<?> cachedJson(String schoolId, String subKey, java.util.function.Supplier<?> loader) {
        return studentCache.toResponse(
                dataCache.getJson(schoolId, subKey, loader, Dep.FINANCE),
                currentRequest.getHeader("Accept-Encoding"));
    }

    /**
     * A bonus can be entered after payroll was already paid. Keep the
     * corresponding SALARY row's bonus (and its Total Due / Paid Amount /
     * Pending Amount / status) synchronized with the current STAFF_BONUS
     * list so salary history remains accurate.
     *
     * BUGFIX: this used to recompute netPaid by hand with a formula that
     * subtracted advanceDeducted directly (double-counting the advance,
     * since it's not repaid again — it's already folded into Paid Amount)
     * and never touched totalDue/amountPaid/pendingAmount/paymentStatus at
     * all. That's what could leave "Paid" showing an amount lower than what
     * was actually given, and a row's status stuck stale after a late bonus
     * edit. Now it goes through calculateSalaryDue(), the same single
     * source of truth paySalary() uses, so a bonus edit can never desync
     * the totals or the status.
     */
    @SuppressWarnings("unchecked")
    private void syncSalaryRecordsWithBonuses(List<?> items, String schoolId) {
        if (isBlank(schoolId)) return;

        Map<String, Double> bonusTotals = new HashMap<>();
        for (Object rawItem : items) {
            if (!(rawItem instanceof Map)) continue;

            Map<String, Object> item = (Map<String, Object>) rawItem;
            String staffId = str(item, "staffId");
            if (isBlank(staffId)) staffId = str(item, "id");
            String monthKey = str(item, "monthKey");
            Double amount;
            try {
                amount = doubleOrNull(item, "amount");
            } catch (Exception ignored) {
                amount = null;
            }

            if (isBlank(staffId) || isBlank(monthKey) || amount == null) continue;
            String key = staffId + "\u0000" + monthKey;
            bonusTotals.put(key, bonusTotals.getOrDefault(key, 0.0) + amount);
        }

        List<Finance> salaryRecords =
                financeRepository.findByRecordTypeAndSchoolIdOrderByCreatedAtAsc(
                        Finance.TYPE_SALARY, schoolId);
        for (Finance salary : salaryRecords) {
            String key = salary.getStaffId() + "\u0000" + salary.getMonthKey();
            double updatedBonus = bonusTotals.getOrDefault(key, 0.0);
            if (Math.abs(nz(salary.getBonus()) - updatedBonus) <= 0.01) continue;

            salary.setBonus(updatedBonus);
            // netPaid (this transaction's cash) doesn't change just because
            // the gross went up — the extra bonus simply increases Total
            // Due, which shows up as Pending Amount until it's actually
            // paid out. Recompute everything else off of that.
            salary.calculateSalaryDue();
            financeRepository.save(salary);
        }
    }

    // BUGFIX — "generated voucher disappears after navigating away and
    // back" (and the equivalent risk for custom fees / staff bonus / staff
    // fines / expenses / staff advances, which all share this bulkSave
    // path): this method implements "replace the whole list" as two
    // separate statements — deleteByRecordTypeAndSchoolId(...) followed by
    // saveAll(rows) — with no transaction boundary around them. A GET
    // request from another request thread (e.g. the frontend's 10-second
    // live-sync poll) could execute in the gap between those two
    // statements and see the table with this recordType's rows already
    // deleted but not yet re-inserted, i.e. an empty list, even though the
    // save as a whole "succeeded" a moment later.
    //
    // NOTE: @Transactional is applied on each public PUT endpoint below
    // (savePlanX methods) rather than here. Spring's default @Transactional
    // support is proxy-based and only intercepts calls that come in through
    // the proxy from OUTSIDE the class — a private method called via
    // `this.bulkSave(...)` from another method in the same class bypasses
    // the proxy entirely, so annotating this private method would silently
    // do nothing.
    @SuppressWarnings("unchecked")
    private ResponseEntity<?> bulkSave(String recordType, Map<String, Object> payload) {
        String schoolId = str(payload, "schoolId");
        if (isBlank(schoolId)) return badRequest("schoolId is required.");
        // Covers custom-fees, staff-bonus, staff-fines, expenses, vouchers
        // and staff-advances PUT endpoints — they all funnel through here,
        // so gating it once gates every bulk finance write path.
        planEnforcementService.requireFeature(schoolId, PlanEnforcementService.FEATURE_FINANCE);

        Object itemsObj = payload.get("items");
        if (!(itemsObj instanceof List)) {
            return badRequest("items array is required.");
        }
        List<Object> items = (List<Object>) itemsObj;

        // Replace-the-whole-list semantics, same as the frontend's saveXData() functions.
        financeRepository.deleteByRecordTypeAndSchoolId(recordType, schoolId);

        List<Finance> rows = new ArrayList<>();
        for (Object item : items) {
            Finance row = new Finance();
            row.setSchoolId(schoolId);
            row.setRecordType(recordType);
            try {
                row.setPayloadJson(objectMapper.writeValueAsString(item));
                JsonNode node = objectMapper.valueToTree(item);
                if (node.hasNonNull("monthKey")) row.setMonthKey(node.get("monthKey").asText());
            } catch (Exception e) {
                continue; // skip an item that can't be serialized rather than failing the whole save
            }
            rows.add(row);
        }
        financeRepository.saveAll(rows);

        return ResponseEntity.ok(bulkList(recordType, schoolId));
    }

    // =========================================================
    // Helpers
    // =========================================================
    private Student findStudentInSchool(String regNoOrId, String schoolId) {
        Optional<Student> studentOpt = studentRepository.findByRegNoAndSchoolId(regNoOrId, schoolId);
        if (studentOpt.isEmpty()) {
            try {
                Long numericId = Long.parseLong(regNoOrId);
                studentOpt = studentRepository.findById(numericId);
            } catch (Exception e) {
                // not numeric — leave empty
            }
        }
        // Scope by schoolId so one school can never pull up / create finance
        // rows for a student that actually belongs to a different school.
        if (studentOpt.isPresent()
                && schoolId.equals(studentOpt.get().getSchoolId())
                && isActiveStudent(studentOpt.get())) {
            return studentOpt.get();
        }
        return null;
    }

    // NOTE: reading back already-recorded finance history (status-all,
    // all-fines, fine-details above) deliberately does NOT re-check the
    // linked student's current status any more — see the BUGFIX comments on
    // those endpoints. isActiveStudent() below is still used to gate
    // creating/billing NEW records for a student (findStudentInSchool).
    private boolean isActiveStudent(Student student) {
        if (student == null) return false;
        String status = student.getStatus();
        return isBlank(status) || "active".equalsIgnoreCase(status.trim());
    }

    /**
     * Stamps a student-fee master row with the date its latest payment was
     * made: payDate/payTime (display strings, same style as FINE rows) and
     * lastTransactionDate (what Reports reads). `isoDate` is yyyy-MM-dd as
     * chosen by the admin; blank or unparseable falls back to today. Today's
     * date keeps the real current time; any other date is recorded at noon so
     * a timezone offset can never push it onto a neighbouring day.
     */
    private void applyPaymentDate(Finance master, String isoDate) {
        LocalDate day = null;
        if (!isBlank(isoDate)) {
            try {
                day = LocalDate.parse(isoDate.trim());
            } catch (Exception ignored) {
                // fall through to "today"
            }
        }
        LocalDateTime when;
        if (day == null || day.equals(LocalDate.now())) {
            when = LocalDateTime.now();
        } else {
            when = day.atTime(LocalTime.NOON);
        }
        master.setLastTransactionDate(Date.from(when.atZone(ZoneId.systemDefault()).toInstant()));
        master.setPayDate(when.format(DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH)));
        master.setPayTime(when.format(DateTimeFormatter.ofPattern("hh:mm a", Locale.ENGLISH)));
    }

    private boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private double nz(Double d) {
        return d != null ? d : 0.0;
    }

    private String str(Map<String, Object> payload, String key) {
        Object v = payload.get(key);
        return v != null ? v.toString() : null;
    }

    private Double doubleOrNull(Map<String, Object> payload, String key) {
        Object v = payload.get(key);
        if (v == null) return null;
        return Double.parseDouble(v.toString());
    }

    private double doubleOr(Map<String, Object> payload, String key, double fallback) {
        Object v = payload.get(key);
        if (v == null) return fallback;
        return Double.parseDouble(v.toString());
    }

    private String nextMonthKey(String monthKey) {
        try {
            return YearMonth.parse(monthKey, DateTimeFormatter.ofPattern("yyyy-MM"))
                    .plusMonths(1)
                    .format(DateTimeFormatter.ofPattern("yyyy-MM"));
        } catch (Exception e) {
            // The endpoint already requires a monthKey.  If an older client
            // sends a non-standard value, keep its original bucket rather
            // than failing an otherwise valid fine submission.
            return monthKey;
        }
    }

    private ResponseEntity<?> badRequest(String message) {
        return ResponseEntity.badRequest().body(errorBody(message));
    }

    private Map<String, String> errorBody(String message) {
        return Collections.singletonMap("error", message);
    }
}
