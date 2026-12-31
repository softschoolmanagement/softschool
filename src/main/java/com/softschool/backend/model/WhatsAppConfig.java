package com.softschool.backend.model;

import jakarta.persistence.*;
import lombok.Data;

/** Per-school WhatsApp automation switches + message templates (one row per school). */
@Entity
@Data
@Table(name = "whatsapp_config", uniqueConstraints = @UniqueConstraint(name = "uk_wa_cfg_school", columnNames = "schoolId"))
public class WhatsAppConfig {
    public static final String DEFAULT_ABSENT =
            "Assalam o Alaikum. Attendance alert from {school}: {student} (Class {class}) was marked ABSENT today ({date}). "
          + "If this is a mistake or your child is on approved leave, please contact the school office.";
    public static final String DEFAULT_VOUCHER =
            "Assalam o Alaikum. Fee voucher from {school}: {student} (Class {class}) for {month}. "
          + "Total amount: Rs. {amount}. Payable: Rs. {balance}. Last date to pay: {duedate}. Thank you.";
    public static final String DEFAULT_REMINDER =
            "Assalam o Alaikum. Fee reminder from {school}: the fee of {student} (Class {class}) for {month} "
          + "was due on {duedate} and Rs. {balance} is still pending. Please pay at your earliest. "
          + "If you have already paid, kindly ignore this message.";

    // Used when a parent has 2+ children (siblings) to tell in ONE message instead of one message per child.
    // {children} = one line per child, {count} = number of children, {student} = their names, {school} {date}.
    public static final String DEFAULT_ABSENT_FAMILY =
            "Assalam o Alaikum. Attendance alert from {school}: {count} of your children were marked ABSENT today ({date}):\n"
          + "{children}\n"
          + "If this is a mistake or your children are on approved leave, please contact the school office.";
    // {amount} / {balance} = the family's total fee / total payable of all the children listed.
    public static final String DEFAULT_VOUCHER_FAMILY =
            "Assalam o Alaikum. Fee voucher from {school} for {month} ({count} children):\n"
          + "{children}\n"
          + "Total amount: Rs. {amount}. Total payable: Rs. {balance}. Last date to pay: {duedate}. Thank you.";
    // {balance} = the family's total still pending (only children who still owe are listed).
    public static final String DEFAULT_REMINDER_FAMILY =
            "Assalam o Alaikum. Fee reminder from {school} for {month}: Rs. {balance} is still pending for your {count} children:\n"
          + "{children}\n"
          + "Due date: {duedate}. Please pay at your earliest. If you have already paid, kindly ignore this message.";

    // Sent when a fee is paid. {paid} = received now, {month} = what was paid (fee month or custom fee name),
    // {status} = "The fee is fully paid." or "Remaining balance: Rs. ...", {date} = payment date, {balance} = still to pay.
    public static final String DEFAULT_PAYMENT =
            "Assalam o Alaikum. {school} has received the fee of {student} (Class {class}) for {month}. "
          + "Amount received: Rs. {paid} on {date}. {status} Thank you.";
    public static final String DEFAULT_PAYMENT_FAMILY =
            "Assalam o Alaikum. {school} has received the fee of your {count} children for {month} on {date}:\n"
          + "{children}\n"
          + "Total received: Rs. {paid}. {status} Thank you.";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, updatable = false)
    private String schoolId;

    private Boolean enabled = false;          // master switch
    private Boolean notifyAbsent = true;      // auto message when a student is marked absent
    private Boolean notifyVoucher = false;    // message the parent when a fee voucher is generated
    private Boolean notifyPayment = true;     // message the parent when a fee is paid (schools saved before this existed: on)
    private Boolean notifyReminder = false;   // on the chosen days around the fee due date, remind ONLY parents whose fee is still pending
    // Fee reminder schedule, relative to the due date. Days are comma lists, e.g. "1,3". Empty + reminderOnDue=false
    // means "no schedule chosen" and the old behaviour applies (one reminder after the deadline + grace days).
    @Column(length = 64) private String reminderBeforeDays = "";   // N days BEFORE the due date
    private Boolean reminderOnDue = false;                          // ON the due date
    @Column(length = 64) private String reminderAfterDays = "";    // N days AFTER the due date
    private Integer dailyLimit;               // this school's own max messages/day (null = no daily limit)

    @Column(length = 1000) private String absentTemplate = DEFAULT_ABSENT;
    @Column(length = 1000) private String voucherTemplate = DEFAULT_VOUCHER;
    @Column(length = 1000) private String reminderTemplate = DEFAULT_REMINDER;
    @Column(length = 1000) private String paymentTemplate = DEFAULT_PAYMENT;

    // One combined message per parent when several children (siblings) are involved. Blank = the defaults above.
    @Column(length = 1000) private String absentFamilyTemplate = DEFAULT_ABSENT_FAMILY;
    @Column(length = 1000) private String voucherFamilyTemplate = DEFAULT_VOUCHER_FAMILY;
    @Column(length = 1000) private String reminderFamilyTemplate = DEFAULT_REMINDER_FAMILY;
    @Column(length = 1000) private String paymentFamilyTemplate = DEFAULT_PAYMENT_FAMILY;

    public boolean isOn()           { return Boolean.TRUE.equals(enabled); }
    public boolean wantsAbsent()    { return isOn() && !Boolean.FALSE.equals(notifyAbsent); }
    public boolean wantsVoucher()   { return isOn() && Boolean.TRUE.equals(notifyVoucher); }
    public boolean wantsPayment()   { return isOn() && !Boolean.FALSE.equals(notifyPayment); }
    public boolean wantsReminder()  { return isOn() && Boolean.TRUE.equals(notifyReminder); }
}
