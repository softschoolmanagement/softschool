package com.softschool.backend.model;

import jakarta.persistence.*;
import lombok.Data;

/** Teacher remark printed on a student's mark sheet (one per student per combination of exams). */
@Entity
@Data
@Table(name = "exam_remarks",
       uniqueConstraints = @UniqueConstraint(name = "uk_exam_remark", columnNames = {"school_id", "student_reg", "sheet_key"}))
public class ExamRemark {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "school_id", nullable = false, length = 100)
    private String schoolId;

    @Column(name = "student_reg", nullable = false, length = 100)
    private String studentReg;

    @Column(name = "sheet_key", nullable = false, length = 250)
    private String sheetKey;

    @Column(name = "remark", nullable = false, length = 300)
    private String remark;
}
