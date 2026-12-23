package com.dypiu.nba.reports.service;

import com.dypiu.nba.dto.*;
import com.dypiu.nba.entity.*;
import com.dypiu.nba.reports.model.ReportType;
import com.dypiu.nba.reports.model.snapshot.*;
import com.dypiu.nba.repository.*;
import com.dypiu.nba.service.AcademicService;
import com.dypiu.nba.service.AtrService;
import com.dypiu.nba.service.AttainmentReportService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.dypiu.nba.reports.excel.CourseOutcomeOrderHelper;

@Service
@RequiredArgsConstructor
@Slf4j
public class ReportSnapshotBuilder {

    private final AttainmentReportService attainmentReportService;
    private final AtrService atrService;
    private final AcademicService academicService;
    private final ProgrammeBatchRepository programmeBatchRepository;
    private final MasterProgrammeRepository masterProgrammeRepository;
    private final ProgrammeBatchCourseRepository programmeBatchCourseRepository;
    private final DepartmentRepository departmentRepository;
    private final SchoolRepository schoolRepository;
    private final ProgrammeOutcomeRepository programmeOutcomeRepository;
    private final PoCompetencyRepository poCompetencyRepository;
    private final ProgrammeSpecificOutcomeRepository programmeSpecificOutcomeRepository;
    private final PsoCompetencyRepository psoCompetencyRepository;
    private final CourseMappingKeywordRepository courseMappingKeywordRepository;
    private final ObjectMapper objectMapper;
    private final com.dypiu.nba.service.AttainmentCalculationService attainmentCalculationService;
    private final ProgrammeBatchIndirectAssessmentRepository indirectAssessmentRepository;
    private final UserRepository userRepository;

    public ProgrammeAttainmentSnapshot buildProgrammeAttainmentSnapshot(
            String masterProgrammeId,
            String programmeBatchId,
            String generatedBy,
            String institutionId) {

        ProgrammeBatch batch = programmeBatchRepository.findById(programmeBatchId)
                .orElseThrow(() -> new IllegalArgumentException("Programme batch not found: " + programmeBatchId));

        String progId = (masterProgrammeId != null && !masterProgrammeId.isBlank())
                ? masterProgrammeId
                : batch.getMasterProgrammeId();

        MasterProgramme programme = (progId != null)
                ? masterProgrammeRepository.findById(progId).orElse(null)
                : null;

        String schoolName = resolveSchoolNameForProgramme(programme);

        ProgrammeBatchAttainmentReportDto report = attainmentReportService.getOrCreateProgrammeAttainmentReport(progId, programmeBatchId);

        // 1. Extract dynamic PO & PSO Codes
        Set<String> poCodeSet = new LinkedHashSet<>();
        Set<String> psoCodeSet = new LinkedHashSet<>();

        if (report.getReport1AverageMappingPO() != null) {
            report.getReport1AverageMappingPO().forEach(r -> {
                if (r.getPoCode() != null) poCodeSet.add(r.getPoCode().toUpperCase());
            });
        }
        if (report.getReport1AverageMappingPSO() != null) {
            report.getReport1AverageMappingPSO().forEach(r -> {
                if (r.getPsoCode() != null) psoCodeSet.add(r.getPsoCode().toUpperCase());
            });
        }
        if (report.getCourseMappingRows() != null) {
            report.getCourseMappingRows().forEach(r -> {
                if (r.getPoValues() != null) poCodeSet.addAll(r.getPoValues().keySet());
                if (r.getPsoValues() != null) psoCodeSet.addAll(r.getPsoValues().keySet());
            });
        }
        if (report.getReport3IndirectAttainmentPO() != null) {
            report.getReport3IndirectAttainmentPO().forEach(r -> {
                if (r.getPoCode() != null) poCodeSet.add(r.getPoCode().toUpperCase());
            });
        }
        if (report.getReport3IndirectAttainmentPSO() != null) {
            report.getReport3IndirectAttainmentPSO().forEach(r -> {
                if (r.getPsoCode() != null) psoCodeSet.add(r.getPsoCode().toUpperCase());
            });
        }
        if (report.getReport4OverallAttainmentPO() != null) {
            report.getReport4OverallAttainmentPO().forEach(r -> {
                if (r.getPoCode() != null) poCodeSet.add(r.getPoCode().toUpperCase());
            });
        }
        if (report.getReport4OverallAttainmentPSO() != null) {
            report.getReport4OverallAttainmentPSO().forEach(r -> {
                if (r.getPsoCode() != null) psoCodeSet.add(r.getPsoCode().toUpperCase());
            });
        }

        List<String> sortedPoCodes = poCodeSet.stream()
                .sorted((a, b) -> extractNumber(a) - extractNumber(b))
                .collect(Collectors.toList());

        List<String> sortedPsoCodes = psoCodeSet.stream()
                .sorted((a, b) -> extractNumber(a) - extractNumber(b))
                .collect(Collectors.toList());

        // 2. Section 1: Average Mapping
        Map<String, BigDecimal> avgMappingStrength = new LinkedHashMap<>();
        BigDecimal mappingSum = BigDecimal.ZERO;
        int mappingCount = 0;

        if (report.getReport1AverageMappingPO() != null) {
            for (ProgrammeBatchAttainmentReportDto.Report1PoRow r : report.getReport1AverageMappingPO()) {
                if (r.getPoCode() != null && r.getProgrammeAverageMapping() != null) {
                    avgMappingStrength.put(r.getPoCode().toUpperCase(), r.getProgrammeAverageMapping());
                    mappingSum = mappingSum.add(r.getProgrammeAverageMapping());
                    mappingCount++;
                }
            }
        }
        if (report.getReport1AverageMappingPSO() != null) {
            for (ProgrammeBatchAttainmentReportDto.Report1PsoRow r : report.getReport1AverageMappingPSO()) {
                if (r.getPsoCode() != null && r.getProgrammeAverageMapping() != null) {
                    avgMappingStrength.put(r.getPsoCode().toUpperCase(), r.getProgrammeAverageMapping());
                    mappingSum = mappingSum.add(r.getProgrammeAverageMapping());
                    mappingCount++;
                }
            }
        }

        List<ProgrammeAttainmentSnapshot.CourseMappingRow> mappingCourses = new ArrayList<>();
        if (report.getCourseMappingRows() != null) {
            for (ProgrammeBatchAttainmentReportDto.CourseContributionRow r : report.getCourseMappingRows()) {
                mappingCourses.add(ProgrammeAttainmentSnapshot.CourseMappingRow.builder()
                        .programmeBatchCourseId(r.getProgrammeBatchCourseId())
                        .courseCode(r.getCourseCode())
                        .courseName(r.getCourseName())
                        .semester(r.getSemester())
                        .poValues(r.getPoValues() != null ? new LinkedHashMap<>(r.getPoValues()) : new LinkedHashMap<>())
                        .psoValues(r.getPsoValues() != null ? new LinkedHashMap<>(r.getPsoValues()) : new LinkedHashMap<>())
                        .build());
            }
        }

        ProgrammeAttainmentSnapshot.AverageMappingSection section1 = ProgrammeAttainmentSnapshot.AverageMappingSection.builder()
                .courses(mappingCourses)
                .averageMappingStrength(avgMappingStrength)
                .overallAverageMappingStrength(mappingCount > 0 ? mappingSum.divide(BigDecimal.valueOf(mappingCount), 2, RoundingMode.HALF_UP) : BigDecimal.ZERO)
                .build();

        // 3. Section 2: Average Direct Attainment
        Map<String, BigDecimal> avgDirectAttainment = new LinkedHashMap<>();
        BigDecimal directSum = BigDecimal.ZERO;
        int directCount = 0;

        if (report.getReport2DirectAttainmentPO() != null) {
            for (ProgrammeBatchAttainmentReportDto.Report2PoRow r : report.getReport2DirectAttainmentPO()) {
                if (r.getPoCode() != null && r.getProgrammeDirectAttainment() != null) {
                    avgDirectAttainment.put(r.getPoCode().toUpperCase(), r.getProgrammeDirectAttainment());
                    directSum = directSum.add(r.getProgrammeDirectAttainment());
                    directCount++;
                }
            }
        }
        if (report.getReport2DirectAttainmentPSO() != null) {
            for (ProgrammeBatchAttainmentReportDto.Report2PsoRow r : report.getReport2DirectAttainmentPSO()) {
                if (r.getPsoCode() != null && r.getProgrammeDirectAttainment() != null) {
                    avgDirectAttainment.put(r.getPsoCode().toUpperCase(), r.getProgrammeDirectAttainment());
                    directSum = directSum.add(r.getProgrammeDirectAttainment());
                    directCount++;
                }
            }
        }

        List<ProgrammeAttainmentSnapshot.CourseDirectRow> directCourses = new ArrayList<>();
        if (report.getCourseDirectAttainmentRows() != null) {
            for (ProgrammeBatchAttainmentReportDto.CourseContributionRow r : report.getCourseDirectAttainmentRows()) {
                directCourses.add(ProgrammeAttainmentSnapshot.CourseDirectRow.builder()
                        .programmeBatchCourseId(r.getProgrammeBatchCourseId())
                        .courseCode(r.getCourseCode())
                        .courseName(r.getCourseName())
                        .semester(r.getSemester())
                        .poValues(r.getPoValues() != null ? new LinkedHashMap<>(r.getPoValues()) : new LinkedHashMap<>())
                        .psoValues(r.getPsoValues() != null ? new LinkedHashMap<>(r.getPsoValues()) : new LinkedHashMap<>())
                        .build());
            }
        }

        ProgrammeAttainmentSnapshot.AverageDirectSection section2 = ProgrammeAttainmentSnapshot.AverageDirectSection.builder()
                .courses(directCourses)
                .averageDirectAttainment(avgDirectAttainment)
                .overallDirectAttainment(directCount > 0 ? directSum.divide(BigDecimal.valueOf(directCount), 2, RoundingMode.HALF_UP) : BigDecimal.ZERO)
                .build();

        // 4. Section 3: Average Indirect Attainment
        Map<String, BigDecimal> avgIndirectAttainment = new LinkedHashMap<>();
        BigDecimal indirectSum = BigDecimal.ZERO;
        int indirectCount = 0;

        if (report.getReport3IndirectAttainmentPO() != null) {
            for (ProgrammeBatchAttainmentReportDto.Report3PoRow r : report.getReport3IndirectAttainmentPO()) {
                if (r.getPoCode() != null && r.getIndirectAttainmentLevel() != null) {
                    avgIndirectAttainment.put(r.getPoCode().toUpperCase(), r.getIndirectAttainmentLevel());
                    if (r.getIndirectAttainmentLevel().compareTo(BigDecimal.ZERO) > 0) {
                        indirectSum = indirectSum.add(r.getIndirectAttainmentLevel());
                        indirectCount++;
                    }
                }
            }
        }
        if (report.getReport3IndirectAttainmentPSO() != null) {
            for (ProgrammeBatchAttainmentReportDto.Report3PsoRow r : report.getReport3IndirectAttainmentPSO()) {
                if (r.getPsoCode() != null && r.getIndirectAttainmentLevel() != null) {
                    avgIndirectAttainment.put(r.getPsoCode().toUpperCase(), r.getIndirectAttainmentLevel());
                    if (r.getIndirectAttainmentLevel().compareTo(BigDecimal.ZERO) > 0) {
                        indirectSum = indirectSum.add(r.getIndirectAttainmentLevel());
                        indirectCount++;
                    }
                }
            }
        }

        List<ProgrammeAttainmentSnapshot.StudentSurveyRow> studentResponses = new ArrayList<>();
        if (report.getStudentSurveyRows() != null) {
            for (ProgrammeBatchAttainmentReportDto.StudentSurveyResponseRow r : report.getStudentSurveyRows()) {
                Map<String, BigDecimal> poMap = new LinkedHashMap<>();
                if (r.getPoRatings() != null) {
                    r.getPoRatings().forEach((k, v) -> {
                        if (v != null && !v.isBlank()) {
                            try { poMap.put(k, new BigDecimal(v.trim())); } catch (Exception ignored) {}
                        }
                    });
                }
                Map<String, BigDecimal> psoMap = new LinkedHashMap<>();
                if (r.getPsoRatings() != null) {
                    r.getPsoRatings().forEach((k, v) -> {
                        if (v != null && !v.isBlank()) {
                            try { psoMap.put(k, new BigDecimal(v.trim())); } catch (Exception ignored) {}
                        }
                    });
                }

                studentResponses.add(ProgrammeAttainmentSnapshot.StudentSurveyRow.builder()
                        .srNo(r.getSrNo())
                        .prn(r.getPrn())
                        .studentName(r.getStudentName())
                        .poRatings(poMap)
                        .psoRatings(psoMap)
                        .build());
            }
        }

        List<ProgrammeAttainmentSnapshot.IndirectAssessmentRow> otherAssessments = new ArrayList<>();
        if (indirectAssessmentRepository != null && programmeBatchId != null) {
            try {
                List<ProgrammeBatchIndirectAssessment> dbAssessments = indirectAssessmentRepository.findByProgrammeBatchIdOrderByCreatedAtAsc(programmeBatchId);
                if (dbAssessments != null) {
                    for (ProgrammeBatchIndirectAssessment a : dbAssessments) {
                        Map<String, BigDecimal> scores = a.getScores();
                        Map<String, BigDecimal> poMap = new LinkedHashMap<>();
                        Map<String, BigDecimal> psoMap = new LinkedHashMap<>();
                        if (scores != null) {
                            scores.forEach((code, val) -> {
                                if (code != null && val != null) {
                                    if (code.toUpperCase().startsWith("PSO")) {
                                        psoMap.put(code.toUpperCase(), val);
                                    } else {
                                        poMap.put(code.toUpperCase(), val);
                                    }
                                }
                            });
                        }
                        otherAssessments.add(ProgrammeAttainmentSnapshot.IndirectAssessmentRow.builder()
                                .id(a.getId())
                                .eventTitle(a.getName())
                                .assessmentType(a.getType())
                                .poValues(poMap)
                                .psoValues(psoMap)
                                .build());
                    }
                }
            } catch (Exception e) {
                log.warn("Could not fetch indirect assessments for batch {}: {}", programmeBatchId, e.getMessage());
            }
        }

        ProgrammeAttainmentSnapshot.AverageIndirectSection section3 = ProgrammeAttainmentSnapshot.AverageIndirectSection.builder()
                .surveyType("Graduate Exit Survey")
                .totalStudents(studentResponses.size())
                .studentResponses(studentResponses)
                .otherAssessments(otherAssessments)
                .averageIndirectAttainment(avgIndirectAttainment)
                .overallIndirectAttainment(indirectCount > 0 ? indirectSum.divide(BigDecimal.valueOf(indirectCount), 2, RoundingMode.HALF_UP) : BigDecimal.ZERO)
                .build();

        // 5. Section 4: Overall Attainment
        Map<String, BigDecimal> finalAttainments = new LinkedHashMap<>();
        if (report.getReport4OverallAttainmentPO() != null) {
            for (ProgrammeBatchAttainmentReportDto.Report4PoRow r : report.getReport4OverallAttainmentPO()) {
                if (r.getPoCode() != null && r.getFinalAttainment() != null) {
                    finalAttainments.put(r.getPoCode().toUpperCase(), r.getFinalAttainment());
                }
            }
        }
        if (report.getReport4OverallAttainmentPSO() != null) {
            for (ProgrammeBatchAttainmentReportDto.Report4PsoRow r : report.getReport4OverallAttainmentPSO()) {
                if (r.getPsoCode() != null && r.getFinalAttainment() != null) {
                    finalAttainments.put(r.getPsoCode().toUpperCase(), r.getFinalAttainment());
                }
            }
        }

        BigDecimal positiveOverallSum = BigDecimal.ZERO;
        int positiveOverallCount = 0;
        for (BigDecimal val : finalAttainments.values()) {
            if (val != null && val.compareTo(BigDecimal.ZERO) > 0) {
                positiveOverallSum = positiveOverallSum.add(val);
                positiveOverallCount++;
            }
        }
        BigDecimal resolvedOverallProgrammeAttainment = positiveOverallCount > 0
                ? positiveOverallSum.divide(BigDecimal.valueOf(positiveOverallCount), 2, RoundingMode.HALF_UP)
                : (report.getOverallProgrammeAttainment() != null ? report.getOverallProgrammeAttainment() : BigDecimal.ZERO);

        ProgrammeAttainmentSnapshot.OverallAttainmentSection section4 = ProgrammeAttainmentSnapshot.OverallAttainmentSection.builder()
                .directWeightPercentage(new BigDecimal("80.00"))
                .indirectWeightPercentage(new BigDecimal("20.00"))
                .averageMappingStrength(avgMappingStrength)
                .averageDirectAttainment(avgDirectAttainment)
                .averageIndirectAttainment(avgIndirectAttainment)
                .finalAttainments(finalAttainments)
                .overallProgrammeAttainment(resolvedOverallProgrammeAttainment)
                .build();

        String batchYears = (batch.getStartYear() != null && batch.getEndYear() != null)
                ? (batch.getStartYear() + "-" + batch.getEndYear())
                : batch.getName();

        String deptName = null;
        if (programme != null) {
            deptName = (programme.getDepartmentName() != null && !programme.getDepartmentName().isBlank())
                    ? programme.getDepartmentName()
                    : null;
            if (deptName == null && programme.getDepartmentId() != null) {
                try {
                    Department d = departmentRepository.findById(programme.getDepartmentId()).orElse(null);
                    if (d != null) deptName = d.getName();
                } catch (Exception ignored) {}
            }
        }

        return ProgrammeAttainmentSnapshot.builder()
                .reportType(ReportType.PROGRAMME_ATTAINMENT)
                .institutionId(institutionId != null ? institutionId : "DYPIU")
                .institutionName("D. Y. PATIL INTERNATIONAL UNIVERSITY, PUNE")
                .schoolName(schoolName)
                .departmentName(deptName)
                .academicYear(batchYears)
                .generatedBy(generatedBy != null ? generatedBy : "System")
                .generatedAt(ZonedDateTime.now())
                .masterProgrammeId(progId)
                .masterProgrammeCode(programme != null ? programme.getCode() : "")
                .masterProgrammeName(programme != null ? programme.getName() : batch.getProgrammeName())
                .programmeBatchId(programmeBatchId)
                .programmeBatchName(batch.getName())
                .academicBatchYears(batchYears)
                .poCodes(sortedPoCodes)
                .psoCodes(sortedPsoCodes)
                .section1AverageMapping(section1)
                .section2AverageDirect(section2)
                .section3AverageIndirect(section3)
                .section4OverallAttainment(section4)
                .build();
    }

    public CourseAttainmentSnapshot buildCourseAttainmentSnapshot(
            String programmeBatchCourseId,
            String generatedBy,
            String institutionId) {

        ProgrammeBatchCourse pbc = programmeBatchCourseRepository.findById(programmeBatchCourseId)
                .orElseThrow(() -> new IllegalArgumentException("Course offering not found: " + programmeBatchCourseId));

        ProgrammeBatch batch = programmeBatchRepository.findById(pbc.getProgrammeBatchId()).orElse(null);

        String schoolName = resolveSchoolNameForOffering(pbc);

        CourseAttainmentReportDto dto = attainmentReportService.getOrCreateCourseAttainmentReport(programmeBatchCourseId);

        List<CourseAttainmentSnapshot.CoMappingRow> t1 = new ArrayList<>();
        if (dto.getTable1Mapping() != null) {
            for (CourseAttainmentReportDto.Table1Row r : dto.getTable1Mapping()) {
                t1.add(CourseAttainmentSnapshot.CoMappingRow.builder()
                        .coCode(r.getCoCode())
                        .poMappings(r.getPoMappings() != null ? new LinkedHashMap<>(r.getPoMappings()) : new LinkedHashMap<>())
                        .psoMappings(r.getPsoMappings() != null ? new LinkedHashMap<>(r.getPsoMappings()) : new LinkedHashMap<>())
                        .build());
            }
        }

        List<CourseAttainmentSnapshot.OutcomeContributionRow> t2Po = new ArrayList<>();
        if (dto.getTable2DirectPO() != null) {
            for (CourseAttainmentReportDto.Table2PoRow r : dto.getTable2DirectPO()) {
                t2Po.add(CourseAttainmentSnapshot.OutcomeContributionRow.builder()
                        .outcomeCode(r.getPoCode())
                        .averageMapping(r.getAverageMapping())
                        .directContribution(r.getDirectContribution())
                        .build());
            }
        }

        List<CourseAttainmentSnapshot.OutcomeContributionRow> t2Pso = new ArrayList<>();
        if (dto.getTable2DirectPSO() != null) {
            for (CourseAttainmentReportDto.Table2PsoRow r : dto.getTable2DirectPSO()) {
                t2Pso.add(CourseAttainmentSnapshot.OutcomeContributionRow.builder()
                        .outcomeCode(r.getPsoCode())
                        .averageMapping(r.getAverageMapping())
                        .directContribution(r.getDirectContribution())
                        .build());
            }
        }

        List<CourseAttainmentSnapshot.CoAttainmentRow> t3 = new ArrayList<>();
        if (dto.getTable3CoAttainments() != null) {
            for (CourseAttainmentReportDto.Table3Row r : dto.getTable3CoAttainments()) {
                t3.add(CourseAttainmentSnapshot.CoAttainmentRow.builder()
                        .coCode(r.getCoCode())
                        .statement(r.getStatement())
                        .targetLevel(r.getTargetLevel())
                        .directPercentage(r.getDirectPercentage())
                        .directLevel(r.getDirectLevel())
                        .indirectPercentage(r.getIndirectPercentage())
                        .indirectScore(r.getIndirectScore())
                        .indirectLevel(r.getIndirectLevel())
                        .finalAttainment(r.getFinalAttainment())
                        .targetMet(r.getTargetMet())
                        .build());
            }
        }

        t1.sort(Comparator.comparing(CourseAttainmentSnapshot.CoMappingRow::getCoCode, CourseOutcomeOrderHelper.NATURAL_ORDER));
        t3.sort(Comparator.comparing(CourseAttainmentSnapshot.CoAttainmentRow::getCoCode, CourseOutcomeOrderHelper.NATURAL_ORDER));

        Set<String> poSet = new LinkedHashSet<>();
        Set<String> psoSet = new LinkedHashSet<>();
        t1.forEach(r -> {
            poSet.addAll(r.getPoMappings().keySet());
            psoSet.addAll(r.getPsoMappings().keySet());
        });

        List<String> sortedPo = poSet.stream().sorted((a, b) -> extractNumber(a) - extractNumber(b)).toList();
        List<String> sortedPso = psoSet.stream().sorted((a, b) -> extractNumber(a) - extractNumber(b)).toList();

        // Resolve POs, competencies, and keywords
        List<ProgrammeOutcome> pos = Collections.emptyList();
        if (batch != null && batch.getId() != null) {
            pos = programmeOutcomeRepository.findByProgrammeBatchIdOrderByCodeAsc(batch.getId());
        }
        if (pos.isEmpty() && batch != null && batch.getMasterProgrammeId() != null) {
            pos = programmeOutcomeRepository.findByProgrammeBatchIdOrderByCodeAsc(batch.getMasterProgrammeId());
        }

        Map<String, Object> poKwStore = Collections.emptyMap();
        try {
            Optional<CourseMappingKeyword> poKwOpt = courseMappingKeywordRepository
                    .findByProgrammeBatchCourseIdAndKeywordType(programmeBatchCourseId, "PO");
            if (poKwOpt.isPresent() && poKwOpt.get().getKeywordsJson() != null) {
                poKwStore = objectMapper.readValue(poKwOpt.get().getKeywordsJson(), new TypeReference<Map<String, Object>>() {});
            }
        } catch (Exception e) {
            log.warn("Failed to load PO keywords for offering: {}", programmeBatchCourseId, e);
        }

        List<CourseAttainmentSnapshot.PoDetailRow> poDetails = new ArrayList<>();
        for (ProgrammeOutcome po : pos) {
            List<PoCompetency> comps = poCompetencyRepository.findByPoIdOrderByCodeAsc(po.getId());
            comps.sort(Comparator.comparing(PoCompetency::getCode, (a, b) -> extractNumber(a) - extractNumber(b)));

            List<CourseAttainmentSnapshot.CompetencyDetailRow> compRows = new ArrayList<>();
            for (int i = 0; i < comps.size(); i++) {
                PoCompetency comp = comps.get(i);
                Map<String, String> coKeywords = new LinkedHashMap<>();
                Map<String, String> coMappings = new LinkedHashMap<>();

                populateCoKeywordsForCompetency(poKwStore, po.getCode(), comp.getCode(), i, coKeywords, coMappings);

                compRows.add(CourseAttainmentSnapshot.CompetencyDetailRow.builder()
                        .competencyCode(comp.getCode())
                        .statement(comp.getStatement())
                        .coKeywords(coKeywords)
                        .coMappings(coMappings)
                        .build());
            }

            poDetails.add(CourseAttainmentSnapshot.PoDetailRow.builder()
                    .poCode(po.getCode())
                    .statement(po.getStatement())
                    .competencies(compRows)
                    .build());
        }

        // Resolve PSOs, competencies, and keywords
        List<ProgrammeSpecificOutcome> psos = Collections.emptyList();
        if (batch != null && batch.getId() != null) {
            psos = programmeSpecificOutcomeRepository.findByProgrammeBatchIdOrderByCodeAsc(batch.getId());
        }
        if (psos.isEmpty() && batch != null && batch.getMasterProgrammeId() != null) {
            psos = programmeSpecificOutcomeRepository.findByProgrammeBatchIdOrderByCodeAsc(batch.getMasterProgrammeId());
        }

        Map<String, Object> psoKwStore = Collections.emptyMap();
        try {
            Optional<CourseMappingKeyword> psoKwOpt = courseMappingKeywordRepository
                    .findByProgrammeBatchCourseIdAndKeywordType(programmeBatchCourseId, "PSO");
            if (psoKwOpt.isPresent() && psoKwOpt.get().getKeywordsJson() != null) {
                psoKwStore = objectMapper.readValue(psoKwOpt.get().getKeywordsJson(), new TypeReference<Map<String, Object>>() {});
            }
        } catch (Exception e) {
            log.warn("Failed to load PSO keywords for offering: {}", programmeBatchCourseId, e);
        }

        List<CourseAttainmentSnapshot.PsoDetailRow> psoDetails = new ArrayList<>();
        for (ProgrammeSpecificOutcome pso : psos) {
            List<PsoCompetency> comps = psoCompetencyRepository.findByPsoIdOrderByCodeAsc(pso.getId());
            comps.sort(Comparator.comparing(PsoCompetency::getCode, (a, b) -> extractNumber(a) - extractNumber(b)));

            List<CourseAttainmentSnapshot.CompetencyDetailRow> compRows = new ArrayList<>();
            for (int i = 0; i < comps.size(); i++) {
                PsoCompetency comp = comps.get(i);
                Map<String, String> coKeywords = new LinkedHashMap<>();
                Map<String, String> coMappings = new LinkedHashMap<>();

                populateCoKeywordsForCompetency(psoKwStore, pso.getCode(), comp.getCode(), i, coKeywords, coMappings);

                compRows.add(CourseAttainmentSnapshot.CompetencyDetailRow.builder()
                        .competencyCode(comp.getCode())
                        .statement(comp.getStatement())
                        .coKeywords(coKeywords)
                        .coMappings(coMappings)
                        .build());
            }

            psoDetails.add(CourseAttainmentSnapshot.PsoDetailRow.builder()
                    .psoCode(pso.getCode())
                    .statement(pso.getStatement())
                    .competencies(compRows)
                    .build());
        }

        String batchYears = (batch != null && batch.getStartYear() != null && batch.getEndYear() != null)
                ? batch.getStartYear() + "-" + batch.getEndYear()
                : (batch != null ? batch.getName() : "");

        CourseAttainmentSnapshot.ExaminationSection examSection = null;
        try {
            if (attainmentCalculationService != null) {
                ExaminationAttainmentResultDto examDto = attainmentCalculationService.getExaminationAttainment(programmeBatchCourseId);
                if (examDto != null) {
                    List<CourseAttainmentSnapshot.StudentMarksRow> studentRows = new ArrayList<>();
                    if (examDto.getStudentMarks() != null) {
                        for (StudentMarksRowDto sm : examDto.getStudentMarks()) {
                            studentRows.add(CourseAttainmentSnapshot.StudentMarksRow.builder()
                                    .srNo(sm.getSrNo())
                                    .prn(sm.getPrn())
                                    .studentName(sm.getStudentName())
                                    .coMarks(sm.getCoMarks() != null ? new LinkedHashMap<>(sm.getCoMarks()) : new LinkedHashMap<>())
                                    .build());
                        }
                    }

                    List<String> examCoCodes = new ArrayList<>();
                    if (dto.getTable3CoAttainments() != null && !dto.getTable3CoAttainments().isEmpty()) {
                        examCoCodes = dto.getTable3CoAttainments().stream()
                                .map(CourseAttainmentReportDto.Table3Row::getCoCode)
                                .toList();
                    } else if (examDto.getCoMaxMarks() != null && !examDto.getCoMaxMarks().isEmpty()) {
                        examCoCodes = new ArrayList<>(examDto.getCoMaxMarks().keySet());
                    }

                    String className = (pbc.getSemester() != null ? "Semester " + pbc.getSemester() : "Class");

                    examSection = CourseAttainmentSnapshot.ExaminationSection.builder()
                            .courseName(pbc.getEffectiveCourseName())
                            .className(className)
                            .academicYear(batchYears)
                            .totalStudents(examDto.getTotalStudents() != null && examDto.getTotalStudents() > 0 ? examDto.getTotalStudents() : studentRows.size())
                            .thresholdPercentage(examDto.getThresholdPercentage() != null ? examDto.getThresholdPercentage() : new BigDecimal("60.00"))
                            .coCodes(examCoCodes)
                            .coMaxMarks(examDto.getCoMaxMarks() != null ? new LinkedHashMap<>(examDto.getCoMaxMarks()) : new LinkedHashMap<>())
                            .coThresholdMarks(examDto.getCoThresholdMarks() != null ? new LinkedHashMap<>(examDto.getCoThresholdMarks()) : new LinkedHashMap<>())
                            .studentsAboveThreshold(examDto.getStudentsAboveThreshold() != null ? new LinkedHashMap<>(examDto.getStudentsAboveThreshold()) : new LinkedHashMap<>())
                            .percentageAboveThreshold(examDto.getPercentageAboveThreshold() != null ? new LinkedHashMap<>(examDto.getPercentageAboveThreshold()) : new LinkedHashMap<>())
                            .students(studentRows)
                            .build();
                }
            }
        } catch (Exception e) {
            log.warn("Failed to load examination attainment data for offering: {}", programmeBatchCourseId, e);
        }

        CourseAttainmentSnapshot.SurveySection surveySection = null;
        try {
            if (attainmentCalculationService != null) {
                SurveyAttainmentResultDto surveyDto = attainmentCalculationService.getSurveyAttainment(programmeBatchCourseId);
                if (surveyDto != null) {
                    List<CourseAttainmentSnapshot.SurveyResponseRow> respRows = new ArrayList<>();
                    if (surveyDto.getSurveyResponses() != null) {
                        for (SurveyResponseRowDto sr : surveyDto.getSurveyResponses()) {
                            Map<String, String> feedbacks = new LinkedHashMap<>();
                            if (sr.getCoFeedbacks() != null) {
                                for (Map.Entry<String, String> e : sr.getCoFeedbacks().entrySet()) {
                                    if (e.getValue() != null && !e.getValue().isBlank()) {
                                        String val = e.getValue().trim();
                                        if ("1".equals(val) || "1.0".equals(val)) val = "Slight";
                                        else if ("2".equals(val) || "2.0".equals(val)) val = "Moderate";
                                        else if ("3".equals(val) || "3.0".equals(val)) val = "Substantial";
                                        feedbacks.put(e.getKey(), val);
                                    }
                                }
                            }
                            if (sr.getCoRatings() != null) {
                                sr.getCoRatings().forEach((k, v) -> {
                                    if (v != null && (!feedbacks.containsKey(k) || feedbacks.get(k).isBlank())) {
                                        int r = (int) Math.round(v.doubleValue());
                                        feedbacks.put(k, r == 3 ? "Substantial" : (r == 2 ? "Moderate" : "Slight"));
                                    }
                                });
                            }
                            respRows.add(CourseAttainmentSnapshot.SurveyResponseRow.builder()
                                    .srNo(sr.getSrNo())
                                    .coFeedbacks(feedbacks)
                                    .build());
                        }
                    }

                    List<String> surveyCoCodes = new ArrayList<>();
                    if (dto.getTable3CoAttainments() != null && !dto.getTable3CoAttainments().isEmpty()) {
                        surveyCoCodes = dto.getTable3CoAttainments().stream()
                                .map(CourseAttainmentReportDto.Table3Row::getCoCode)
                                .toList();
                    } else if (surveyDto.getLevel1Counts() != null && !surveyDto.getLevel1Counts().isEmpty()) {
                        surveyCoCodes = new ArrayList<>(surveyDto.getLevel1Counts().keySet());
                    }

                    Map<String, BigDecimal> overallIndirectPct = new LinkedHashMap<>();
                    if (surveyDto.getOverallIndirectPercentages() != null && !surveyDto.getOverallIndirectPercentages().isEmpty()) {
                        overallIndirectPct.putAll(surveyDto.getOverallIndirectPercentages());
                    } else if (dto.getTable3CoAttainments() != null) {
                        for (CourseAttainmentReportDto.Table3Row r : dto.getTable3CoAttainments()) {
                            if (r.getIndirectPercentage() != null) {
                                overallIndirectPct.put(r.getCoCode(), r.getIndirectPercentage());
                            }
                        }
                    }

                    surveySection = CourseAttainmentSnapshot.SurveySection.builder()
                            .totalStudents(surveyDto.getTotalStudents() != null && surveyDto.getTotalStudents() > 0 ? surveyDto.getTotalStudents() : respRows.size())
                            .coCodes(surveyCoCodes)
                            .level1Counts(surveyDto.getLevel1Counts() != null ? new LinkedHashMap<>(surveyDto.getLevel1Counts()) : new LinkedHashMap<>())
                            .level2Counts(surveyDto.getLevel2Counts() != null ? new LinkedHashMap<>(surveyDto.getLevel2Counts()) : new LinkedHashMap<>())
                            .level3Counts(surveyDto.getLevel3Counts() != null ? new LinkedHashMap<>(surveyDto.getLevel3Counts()) : new LinkedHashMap<>())
                            .level1Percentages(surveyDto.getLevel1Percentages() != null ? new LinkedHashMap<>(surveyDto.getLevel1Percentages()) : new LinkedHashMap<>())
                            .level2Percentages(surveyDto.getLevel2Percentages() != null ? new LinkedHashMap<>(surveyDto.getLevel2Percentages()) : new LinkedHashMap<>())
                            .level3Percentages(surveyDto.getLevel3Percentages() != null ? new LinkedHashMap<>(surveyDto.getLevel3Percentages()) : new LinkedHashMap<>())
                            .overallIndirectPercentages(overallIndirectPct)
                            .responses(respRows)
                            .build();
                }
            }
        } catch (Exception e) {
            log.warn("Failed to load survey attainment data for offering: {}", programmeBatchCourseId, e);
        }

        // Resolve Course Coordinator Name (strictly user's real name instead of username)
        String coordinatorName = null;
        if (pbc.getCourseCoordinatorId() != null && userRepository != null) {
            coordinatorName = userRepository.findById(pbc.getCourseCoordinatorId())
                    .map(User::getName)
                    .filter(n -> !n.isBlank())
                    .orElse(null);
        }
        if (coordinatorName == null && pbc.getCourseCoordinatorName() != null && !pbc.getCourseCoordinatorName().isBlank()) {
            String rawCoord = pbc.getCourseCoordinatorName().trim();
            if (userRepository != null) {
                coordinatorName = userRepository.findByUsernameIgnoreCaseOrEmailIgnoreCase(rawCoord, rawCoord)
                        .map(User::getName)
                        .filter(n -> !n.isBlank())
                        .orElse(rawCoord);
            } else {
                coordinatorName = rawCoord;
            }
        }
        if (coordinatorName == null && pbc.getAssignedFaculty() != null && !pbc.getAssignedFaculty().isBlank()) {
            String rawFaculty = pbc.getAssignedFaculty().trim();
            if (userRepository != null) {
                coordinatorName = userRepository.findByUsernameIgnoreCaseOrEmailIgnoreCase(rawFaculty, rawFaculty)
                        .map(User::getName)
                        .filter(n -> !n.isBlank())
                        .orElse(rawFaculty);
            } else {
                coordinatorName = rawFaculty;
            }
        }
        if (coordinatorName == null && generatedBy != null && !generatedBy.isBlank()) {
            String rawGen = generatedBy.trim();
            if (userRepository != null) {
                coordinatorName = userRepository.findByUsernameIgnoreCaseOrEmailIgnoreCase(rawGen, rawGen)
                        .map(User::getName)
                        .filter(n -> !n.isBlank())
                        .orElse(null);
            }
        }
        if (coordinatorName == null || coordinatorName.isBlank()) {
            coordinatorName = (pbc.getCourseCoordinatorName() != null && !pbc.getCourseCoordinatorName().isBlank())
                    ? pbc.getCourseCoordinatorName()
                    : "Course Coordinator";
        }

        return CourseAttainmentSnapshot.builder()
                .reportType(ReportType.COURSE_ATTAINMENT)
                .institutionId(institutionId != null ? institutionId : "DYPIU")
                .institutionName("D. Y. PATIL INTERNATIONAL UNIVERSITY, PUNE")
                .schoolName(schoolName)
                .academicYear(batchYears)
                .generatedBy(generatedBy != null ? generatedBy : "Course Coordinator")
                .courseCoordinatorName(coordinatorName)
                .generatedAt(ZonedDateTime.now())
                .programmeBatchCourseId(programmeBatchCourseId)
                .masterCourseId(pbc.getMasterCourseId())
                .courseCode(pbc.getEffectiveCourseCode() != null ? pbc.getEffectiveCourseCode() : "")
                .courseName(pbc.getEffectiveCourseName() != null ? pbc.getEffectiveCourseName() : "")
                .semester(pbc.getSemester())
                .programmeBatchId(pbc.getProgrammeBatchId())
                .batchName(batch != null ? batch.getName() : "")
                .overallCoAttainment(dto.getOverallCoAttainment())
                .directAttainment(dto.getDirectAttainment())
                .indirectAttainment(dto.getIndirectAttainment())
                .poCodes(sortedPo)
                .psoCodes(sortedPso)
                .poDetails(poDetails)
                .psoDetails(psoDetails)
                .table1Mapping(t1)
                .table2DirectPO(t2Po)
                .table2DirectPSO(t2Pso)
                .table3CoAttainments(t3)
                .examinationData(examSection)
                .surveyData(surveySection)
                .build();
    }

    public ProgrammeAtrSnapshot buildProgrammeAtrSnapshot(
            String masterProgrammeId,
            String programmeBatchId,
            String generatedBy,
            String institutionId) {

        ProgrammeBatch batch = programmeBatchRepository.findById(programmeBatchId)
                .orElseThrow(() -> new IllegalArgumentException("Programme batch not found: " + programmeBatchId));

        String progId = (masterProgrammeId != null && !masterProgrammeId.isBlank()) ? masterProgrammeId : batch.getMasterProgrammeId();
        MasterProgramme programme = (progId != null) ? masterProgrammeRepository.findById(progId).orElse(null) : null;
        String schoolName = resolveSchoolNameForProgramme(programme);

        ProgrammeAtrReportDto dto = atrService.getProgrammeAtrReport(progId, programmeBatchId);

        List<ProgrammeAtrSnapshot.AtrOutcomeRow> pos = new ArrayList<>();
        if (dto.getPoOutcomes() != null) {
            for (ProgrammeAtrReportDto.OutcomeRow r : dto.getPoOutcomes()) {
                pos.add(ProgrammeAtrSnapshot.AtrOutcomeRow.builder()
                        .outcomeCode(r.getOutcomeCode())
                        .outcomeStatement(r.getOutcomeStatement())
                        .targetLevel(r.getTargetLevel())
                        .attainmentLevel(r.getAttainmentLevel())
                        .achievementPercentage(r.getAchievementPercentage())
                        .actions(r.getActions() != null ? new ArrayList<>(r.getActions()) : new ArrayList<>())
                        .build());
            }
        }

        List<ProgrammeAtrSnapshot.AtrOutcomeRow> psos = new ArrayList<>();
        if (dto.getPsoOutcomes() != null) {
            for (ProgrammeAtrReportDto.OutcomeRow r : dto.getPsoOutcomes()) {
                psos.add(ProgrammeAtrSnapshot.AtrOutcomeRow.builder()
                        .outcomeCode(r.getOutcomeCode())
                        .outcomeStatement(r.getOutcomeStatement())
                        .targetLevel(r.getTargetLevel())
                        .attainmentLevel(r.getAttainmentLevel())
                        .achievementPercentage(r.getAchievementPercentage())
                        .actions(r.getActions() != null ? new ArrayList<>(r.getActions()) : new ArrayList<>())
                        .build());
            }
        }

        String batchYears = (batch.getStartYear() != null && batch.getEndYear() != null)
                ? batch.getStartYear() + "-" + batch.getEndYear()
                : batch.getName();

        return ProgrammeAtrSnapshot.builder()
                .reportType(ReportType.PROGRAMME_ATR)
                .institutionId(institutionId != null ? institutionId : "DYPIU")
                .institutionName("D. Y. PATIL INTERNATIONAL UNIVERSITY, PUNE")
                .schoolName(schoolName)
                .academicYear(batchYears)
                .generatedBy(generatedBy != null ? generatedBy : "Programme Coordinator")
                .generatedAt(ZonedDateTime.now())
                .programmeAtrId(dto.getProgrammeAtrId())
                .masterProgrammeId(progId)
                .masterProgrammeCode(dto.getProgramme() != null ? dto.getProgramme().getCode() : (programme != null ? programme.getCode() : ""))
                .masterProgrammeName(dto.getProgramme() != null ? dto.getProgramme().getName() : (programme != null ? programme.getName() : ""))
                .programmeBatchId(programmeBatchId)
                .batchName(dto.getBatch() != null ? dto.getBatch().getName() : batch.getName())
                .startYear(dto.getBatch() != null ? dto.getBatch().getStartYear() : "")
                .endYear(dto.getBatch() != null ? dto.getBatch().getEndYear() : "")
                .status(dto.getStatus())
                .poOutcomes(pos)
                .psoOutcomes(psos)
                .build();
    }

    public CourseAtrSnapshot buildCourseAtrSnapshot(
            String programmeBatchCourseId,
            String generatedBy,
            String institutionId) {

        ProgrammeBatchCourse pbc = programmeBatchCourseRepository.findById(programmeBatchCourseId)
                .orElseThrow(() -> new IllegalArgumentException("Course offering not found: " + programmeBatchCourseId));

        ProgrammeBatch batch = programmeBatchRepository.findById(pbc.getProgrammeBatchId()).orElse(null);
        String schoolName = resolveSchoolNameForOffering(pbc);

        CourseAtrReportDto dto = atrService.getCourseAtrReport(programmeBatchCourseId);

        List<CourseAtrSnapshot.AtrOutcomeRow> outcomes = new ArrayList<>();
        if (dto.getOutcomes() != null) {
            for (CourseAtrReportDto.OutcomeRow r : dto.getOutcomes()) {
                outcomes.add(CourseAtrSnapshot.AtrOutcomeRow.builder()
                        .outcomeCode(r.getOutcomeCode())
                        .outcomeStatement(r.getOutcomeStatement())
                        .targetLevel(r.getTargetLevel())
                        .attainmentLevel(r.getAttainmentLevel())
                        .achievementPercentage(r.getAchievementPercentage())
                        .actions(r.getActions() != null ? new ArrayList<>(r.getActions()) : new ArrayList<>())
                        .build());
            }
        }

        String batchYears = (batch != null && batch.getStartYear() != null && batch.getEndYear() != null)
                ? batch.getStartYear() + "-" + batch.getEndYear()
                : (batch != null ? batch.getName() : "");

        return CourseAtrSnapshot.builder()
                .reportType(ReportType.COURSE_ATR)
                .institutionId(institutionId != null ? institutionId : "DYPIU")
                .institutionName("D. Y. PATIL INTERNATIONAL UNIVERSITY, PUNE")
                .schoolName(schoolName)
                .academicYear(batchYears)
                .generatedBy(generatedBy != null ? generatedBy : "Course Coordinator")
                .generatedAt(ZonedDateTime.now())
                .courseAtrId(dto.getCourseAtrId())
                .programmeBatchCourseId(programmeBatchCourseId)
                .masterCourseId(dto.getCourseOffering() != null ? dto.getCourseOffering().getMasterCourseId() : pbc.getMasterCourseId())
                .courseCode(dto.getCourse() != null ? dto.getCourse().getCode() : (pbc.getCourseCodeOverride() != null ? pbc.getCourseCodeOverride() : ""))
                .courseName(dto.getCourse() != null ? dto.getCourse().getName() : (pbc.getCourseNameOverride() != null ? pbc.getCourseNameOverride() : ""))
                .semester(dto.getCourseOffering() != null ? dto.getCourseOffering().getSemester() : pbc.getSemester())
                .programmeBatchId(dto.getCourseOffering() != null ? dto.getCourseOffering().getProgrammeBatchId() : pbc.getProgrammeBatchId())
                .batchName(dto.getBatch() != null ? dto.getBatch().getName() : (batch != null ? batch.getName() : ""))
                .status(dto.getStatus())
                .outcomes(outcomes)
                .build();
    }

    private String resolveSchoolNameForProgramme(MasterProgramme programme) {
        if (programme == null || programme.getDepartmentId() == null) {
            return "School of Engineering and Technology";
        }
        try {
            Department dept = departmentRepository.findById(programme.getDepartmentId()).orElse(null);
            if (dept != null && dept.getSchoolId() != null) {
                School school = schoolRepository.findById(dept.getSchoolId()).orElse(null);
                if (school != null && school.getName() != null && !school.getName().isBlank()) {
                    return school.getName();
                }
            }
            if (dept != null && dept.getName() != null) {
                return dept.getName();
            }
        } catch (Exception e) {
            log.warn("Failed to resolve school name for programme: {}", programme.getId(), e);
        }
        return (programme.getDepartmentName() != null && !programme.getDepartmentName().isBlank())
                ? programme.getDepartmentName()
                : "School of Engineering and Technology";
    }

    private String resolveSchoolNameForOffering(ProgrammeBatchCourse pbc) {
        if (pbc == null) return "School of Engineering and Technology";
        MasterProgramme programme = null;
        if (pbc.getProgrammeBatchId() != null) {
            ProgrammeBatch batch = programmeBatchRepository.findById(pbc.getProgrammeBatchId()).orElse(null);
            if (batch != null && batch.getMasterProgrammeId() != null) {
                programme = masterProgrammeRepository.findById(batch.getMasterProgrammeId()).orElse(null);
            }
        }
        return resolveSchoolNameForProgramme(programme);
    }

    private Object findStoreValueNormalized(Map<String, Object> store, String code) {
        if (store == null || store.isEmpty() || code == null) return null;
        if (store.containsKey(code)) return store.get(code);
        String normCode = code.replaceAll("[^a-zA-Z0-9]", "").toLowerCase();
        for (Map.Entry<String, Object> entry : store.entrySet()) {
            if (entry.getKey() != null && entry.getKey().replaceAll("[^a-zA-Z0-9]", "").toLowerCase().equals(normCode)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private Map<?, ?> findCompetencyKeywordEntry(List<?> kwList, String compCode, int fallbackIndex) {
        if (kwList == null || kwList.isEmpty()) return null;
        if (compCode != null && !compCode.isBlank()) {
            String normComp = compCode.replaceAll("[^a-zA-Z0-9]", "").toLowerCase();
            for (Object item : kwList) {
                if (item instanceof Map<?, ?> m) {
                    Object entryCode = m.get("competencyCode") != null ? m.get("competencyCode") : m.get("code");
                    if (entryCode != null && entryCode.toString().replaceAll("[^a-zA-Z0-9]", "").toLowerCase().equals(normComp)) {
                        return m;
                    }
                }
            }
        }
        if (fallbackIndex >= 0 && fallbackIndex < kwList.size() && kwList.get(fallbackIndex) instanceof Map<?, ?> m) {
            return m;
        }
        return null;
    }

    /**
     * Extracts CO -> keyword string (and "Y" mapping flag) for a single PO/PSO competency.
     * Supports BOTH:
     * 1. Current canonical format written by COMappingMatrix.jsx and CourseMappingExcelImportService:
     *    { "CO1": { "PO1": [ ["kw1", "kw2"], ["kw3"], [] ] }, "CO2": { ... } }
     * 2. Legacy format:
     *    { "PO1": [ { "competencyCode": "C1", "keywords": { "CO1": "kw1" } } ] }
     */
    private void populateCoKeywordsForCompetency(
            Map<String, Object> kwStore,
            String outcomeCode,
            String compCode,
            int compIndex,
            Map<String, String> coKeywords,
            Map<String, String> coMappings) {

        if (kwStore == null || kwStore.isEmpty() || outcomeCode == null || outcomeCode.isBlank()) {
            return;
        }

        // Format 1 (canonical): outer key is CO code, inner key is PO/PSO code, value is List<List<String>>
        for (Map.Entry<String, Object> coEntry : kwStore.entrySet()) {
            String coKey = coEntry.getKey();
            if (coKey == null || coKey.isBlank() || !(coEntry.getValue() instanceof Map<?, ?> outcomeMap)) {
                continue;
            }
            Object outcomeVal = findMapValueNormalized(outcomeMap, outcomeCode);
            if (!(outcomeVal instanceof List<?> compKwGroups)) {
                continue;
            }
            if (compIndex >= 0 && compIndex < compKwGroups.size()) {
                String kwText = formatKeywordValue(compKwGroups.get(compIndex));
                if (!kwText.isEmpty()) {
                    coKeywords.put(coKey, kwText);
                    coMappings.put(coKey, "Y");
                }
            }
        }

        // Format 2 (legacy): outer key is PO/PSO code, value is List<Map{"competencyCode"/"code", "keywords": Map<CO, val>}>
        if (coKeywords.isEmpty()) {
            Object kwObj = findStoreValueNormalized(kwStore, outcomeCode);
            if (kwObj instanceof List<?> kwList) {
                Map<?, ?> kwEntry = findCompetencyKeywordEntry(kwList, compCode, compIndex);
                if (kwEntry != null && kwEntry.get("keywords") instanceof Map<?, ?> kmap) {
                    kmap.forEach((k, v) -> {
                        if (k != null && v != null) {
                            String kwText = formatKeywordValue(v);
                            if (!kwText.isEmpty()) {
                                coKeywords.put(k.toString(), kwText);
                                coMappings.put(k.toString(), "Y");
                            }
                        }
                    });
                }
            }
        }
    }

    private Object findMapValueNormalized(Map<?, ?> map, String code) {
        if (map == null || map.isEmpty() || code == null) return null;
        if (map.containsKey(code)) return map.get(code);
        String normCode = code.replaceAll("[^a-zA-Z0-9]", "").toLowerCase();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null && entry.getKey().toString().replaceAll("[^a-zA-Z0-9]", "").toLowerCase().equals(normCode)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private String formatKeywordValue(Object rawVal) {
        if (rawVal == null) return "";
        if (rawVal instanceof List<?> list) {
            return list.stream()
                    .filter(Objects::nonNull)
                    .map(Object::toString)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .distinct()
                    .collect(Collectors.joining(", "));
        }
        return rawVal.toString().trim();
    }

    private int extractNumber(String code) {
        if (code == null) return 999;
        String digits = code.replaceAll("\\D+", "");
        try {
            return Integer.parseInt(digits);
        } catch (Exception e) {
            return 999;
        }
    }
}
