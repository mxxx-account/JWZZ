package com.jwzz.server.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jwzz.server.auth.UserStore;
import com.jwzz.server.indicator.IndicatorService;
import com.jwzz.server.indicator.IndicatorStore;
import com.jwzz.server.shop.OrderExpiryJob;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@EnabledIfEnvironmentVariable(named = "JWZZ_IT_DB_URL", matches = ".+")
@SpringBootTest(properties = {"app.redis.enabled=false", "demo.doctor.email=", "demo.doctor.password="})
@AutoConfigureMockMvc
@ActiveProfiles("dev")
@Transactional
class ReportEvidenceIntegrationTest {
    private static final LocalDateTime ANCHOR = LocalDateTime.of(2026, 1, 5, 9, 0);
    private static final String SYS = "systolic_bp";
    private static final String DIA = "diastolic_bp";
    private static final String PASSWORD = "SyntheticAgentDemo123!";
    private static final String EVIDENCE = "/api/reports/{reportId}/assistant/evidence";
    private static final String KNOWLEDGE = "/api/reports/{reportId}/assistant/knowledge";
    private static final String SUMMARY = "/api/reports/{reportId}/summary";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired UserStore users;
    @Autowired PasswordEncoder encoder;
    @Autowired IndicatorService indicatorService;
    @Autowired IndicatorStore indicators;
    @Autowired ReportGenerationService generation;
    @Autowired ReportStore reports;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean OrderExpiryJob orderExpiryJob;
    private UserStore.User owner;
    private MockHttpSession ownerSession;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("JWZZ_IT_DB_URL"));
    }

    @BeforeEach
    void signInOwner() throws Exception {
        owner = syntheticUser("USER");
        ownerSession = login(owner.email());
    }

    @Test
    void oldReportUsesItsImmutableSnapshotAndLatestEarlierSameContextPair() throws Exception {
        long report = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, "HOME", "129.5001", "76")).id();
        bloodPressure(owner.id(), ANCHOR.minusDays(4), "HOME", "115", "80");
        bloodPressure(owner.id(), ANCHOR.minusDays(3), "HOME", "122.2500", "78");
        bloodPressure(owner.id(), ANCHOR.minusDays(2), "CLINIC", "170", "95");
        bloodPressure(owner.id(), ANCHOR, "HOME", "166", "91");
        bloodPressure(owner.id(), ANCHOR.plusDays(2), "HOME", "155", "92");
        var anotherUser = syntheticUser("USER");
        bloodPressure(anotherUser.id(), ANCHOR.minusHours(1), "HOME", "145", "89");
        String originalReport = reports.findById(report).orElseThrow().content();
        jdbc.update("UPDATE indicator_record SET numeric_value=160 WHERE user_id=? AND indicator_code=? AND measured_at=?",
            owner.id(), SYS, ANCHOR);

        mvc.perform(get(EVIDENCE, report).session(ownerSession))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.status").value("AVAILABLE"))
            .andExpect(jsonPath("$.current.measuredAt").value("2026-01-05T09:00:00"))
            .andExpect(jsonPath("$.current.context").value("HOME"))
            .andExpect(jsonPath("$.current.systolic").value(129.5001))
            .andExpect(jsonPath("$.previous.measuredAt").value("2026-01-02T09:00:00"))
            .andExpect(jsonPath("$.previous.systolic").value(122.25))
            .andExpect(jsonPath("$.previous.diastolic").value(78))
            .andExpect(jsonPath("$.change.systolic").value(7.2501))
            .andExpect(jsonPath("$.change.diastolic").value(-2))
            .andExpect(jsonPath("$.indicators[0].label").value("收缩压"))
            .andExpect(jsonPath("$.indicators[0].unit").value("mmHg"))
            .andExpect(jsonPath("$.ownerId").doesNotExist())
            .andExpect(jsonPath("$.current.ageYears").doesNotExist())
            .andExpect(jsonPath("$.interpretations").doesNotExist());
        assertEquals(originalReport, reports.findById(report).orElseThrow().content());
    }

    @Test
    void skipsUnverifiedIncompatibleIncompleteAndAmbiguousEntriesWithoutMixingRows() throws Exception {
        long report = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, "HOME", "129", "76")).id();
        var legacy = bloodPressure(owner.id(), ANCHOR.minusHours(1), "HOME", "140", "80");
        var wrongUnit = bloodPressure(owner.id(), ANCHOR.minusHours(2), "HOME", "145", "81");
        var missingDiastolic = bloodPressure(owner.id(), ANCHOR.minusHours(3), "HOME", "150", "85");
        var missingSystolic = bloodPressure(owner.id(), ANCHOR.minusHours(3), "HOME", "151", "86");
        var inconsistent = bloodPressure(owner.id(), ANCHOR.minusHours(4), "HOME", "152", "87");
        var duplicate = bloodPressure(owner.id(), ANCHOR.minusHours(5), "HOME", "153", "88");
        jdbc.update("UPDATE indicator_record SET conversion_version='legacy-unverified' WHERE user_id=? AND entry_id=?",
            owner.id(), legacy);
        jdbc.update("UPDATE indicator_record SET unit='kPa' WHERE user_id=? AND entry_id=? AND indicator_code=?",
            owner.id(), wrongUnit, SYS);
        jdbc.update("DELETE FROM indicator_record WHERE user_id=? AND entry_id=? AND indicator_code=?",
            owner.id(), missingDiastolic, DIA);
        jdbc.update("DELETE FROM indicator_record WHERE user_id=? AND entry_id=? AND indicator_code=?",
            owner.id(), missingSystolic, SYS);
        jdbc.update("UPDATE indicator_record SET measurement_context='CLINIC' WHERE user_id=? AND entry_id=? AND indicator_code=?",
            owner.id(), inconsistent, DIA);
        jdbc.update("""
            INSERT INTO indicator_record (user_id, entry_id, indicator_code, numeric_value, unit, raw_numeric_value,
                raw_unit, conversion_version, measurement_context, measured_at, age_years, pregnant)
            SELECT user_id, entry_id, indicator_code, numeric_value, unit, raw_numeric_value,
                raw_unit, conversion_version, measurement_context, measured_at, age_years, pregnant
            FROM indicator_record WHERE user_id=? AND entry_id=? AND indicator_code=?
            """, owner.id(), duplicate, SYS);

        mvc.perform(get(EVIDENCE, report).session(ownerSession))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("NO_COMPARABLE_HISTORY"))
            .andExpect(jsonPath("$.current.systolic").value(129))
            .andExpect(jsonPath("$.previous").doesNotExist()).andExpect(jsonPath("$.change").doesNotExist());

        bloodPressure(owner.id(), ANCHOR.minusHours(7), "HOME", "119", "75");
        mvc.perform(get(EVIDENCE, report).session(ownerSession))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("AVAILABLE"))
            .andExpect(jsonPath("$.previous.measuredAt").value("2026-01-05T02:00:00"))
            .andExpect(jsonPath("$.change.systolic").value(10)).andExpect(jsonPath("$.change.diastolic").value(1));
    }

    @Test
    void singleReadingIsNotComparedWithItself() throws Exception {
        long report = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, "HOME", "123", "79")).id();
        mvc.perform(get(EVIDENCE, report).session(ownerSession))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("NO_COMPARABLE_HISTORY"))
            .andExpect(jsonPath("$.current.systolic").value(123))
            .andExpect(jsonPath("$.previous").doesNotExist()).andExpect(jsonPath("$.change").doesNotExist());
    }

    @Test
    void unsupportedCategoryAndLegacySnapshotHaveExplicitStatuses() throws Exception {
        String glucose = save(owner.id(), "GLUCOSE", ANCHOR, "FASTING_PLASMA",
            Map.of("blood_glucose", new IndicatorService.ValueInput(new BigDecimal("5.4"), "mmol/L")));
        long glucoseReport = generation.generate(owner.id(), glucose).id();
        long legacyReport = reports.saveGenerated(owner.id(), UUID.randomUUID().toString(), "legacy",
            "{\"title\":\"Old demo\",\"category\":\"BP\"}").id();
        mvc.perform(get(EVIDENCE, glucoseReport).session(ownerSession))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UNSUPPORTED_CATEGORY"))
            .andExpect(jsonPath("$.current").doesNotExist());
        mvc.perform(get(EVIDENCE, legacyReport).session(ownerSession))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UNSUPPORTED_SNAPSHOT"))
            .andExpect(jsonPath("$.current").doesNotExist());
    }

    @Test
    void onlyOwnerCanReadEvenWhenDoctorHasOriginalReportGrant() throws Exception {
        long report = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, "HOME", "128", "79")).id();
        var other = login(syntheticUser("USER").email());
        var doctor = syntheticUser("DOCTOR");
        var doctorSession = login(doctor.email());
        var merchant = login(syntheticUser("MERCHANT").email());
        reports.grant(report, doctor.id());

        mvc.perform(get(EVIDENCE, report)).andExpect(status().isUnauthorized());
        mvc.perform(get(EVIDENCE, report).session(other)).andExpect(status().isNotFound());
        mvc.perform(get(EVIDENCE, Long.MAX_VALUE).session(ownerSession)).andExpect(status().isNotFound());
        mvc.perform(get(EVIDENCE, report).session(merchant)).andExpect(status().isForbidden());
        mvc.perform(get(EVIDENCE, report).session(doctorSession)).andExpect(status().isForbidden());
        mvc.perform(get("/api/reports/{id}", report).session(doctorSession)).andExpect(status().isOk());
        mvc.perform(get(EVIDENCE, report).session(ownerSession)).andExpect(status().isOk());
    }

    @Test
    void knowledgeAnswersWithVersionAndSourcesOrAbstainsWithoutReportValues() throws Exception {
        long report = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, "HOME", "129.5001", "79")).id();
        mvc.perform(get(KNOWLEDGE, report).session(ownerSession))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$[0].id").value("bp-measurement-context"));
        mvc.perform(question(report, ownerSession, "家里和诊室量的血压能直接比吗？"))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.status").value("ANSWERED"))
            .andExpect(jsonPath("$.topic.id").value("bp-comparable-records"))
            .andExpect(jsonPath("$.corpusVersion").value("bp-basics-2026-11-19-v1"))
            .andExpect(jsonPath("$.passages[0].section").value("Things that can affect your blood pressure reading"))
            .andExpect(jsonPath("$.passages[1].url").isNotEmpty())
            .andExpect(jsonPath("$.current").doesNotExist());
        mvc.perform(question(report, ownerSession, "为什么要记录测量条件，我需要停药吗？"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("INSUFFICIENT_EVIDENCE"))
            .andExpect(jsonPath("$.passages").isEmpty());
        mvc.perform(question(report, ownerSession, "KNOWLEDGE-LOG-PRIVACY-SENTINEL".repeat(10))).andExpect(status().isBadRequest());
        mvc.perform(question(report, ownerSession, "   ")).andExpect(status().isBadRequest());
    }

    @Test
    void knowledgeChecksReportKindOwnershipRoleAndCsrf() throws Exception {
        long report = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, "HOME", "128", "79")).id();
        long glucose = reports.saveGenerated(owner.id(), UUID.randomUUID().toString(), "test", "{\"category\":\"GLUCOSE\"}").id();
        var stranger = login(syntheticUser("USER").email());
        var doctor = syntheticUser("DOCTOR");
        var doctorSession = login(doctor.email());
        reports.grant(report, doctor.id());
        mvc.perform(get(KNOWLEDGE, report)).andExpect(status().isUnauthorized());
        mvc.perform(get(KNOWLEDGE, report).session(stranger)).andExpect(status().isNotFound());
        mvc.perform(get(KNOWLEDGE, glucose).session(ownerSession)).andExpect(status().isConflict());
        mvc.perform(question(report, doctorSession, "为什么要记录测量条件？")).andExpect(status().isForbidden());
        mvc.perform(question(report, stranger, "为什么要记录测量条件？")).andExpect(status().isNotFound());
        mvc.perform(post(KNOWLEDGE, report).session(ownerSession)
            .contentType(MediaType.APPLICATION_JSON).content("{\"question\":\"为什么要记录测量条件？\"}"))
            .andExpect(status().isForbidden());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder question(
        long id, MockHttpSession session, String text) throws Exception {
        var csrf = mvc.perform(get("/api/auth/csrf").session(session)).andExpect(status().isOk()).andReturn().getResponse();
        String token = mapper.readTree(csrf.getContentAsString()).path("token").asText();
        return post(KNOWLEDGE, id).session(session).contentType(MediaType.APPLICATION_JSON)
            .cookie(csrf.getCookie("XSRF-TOKEN")).header("X-XSRF-TOKEN", token)
            .content(mapper.writeValueAsString(Map.of("question", text)));
    }

    @Test
    void omittedBloodPressureContextIsNotInferredOrCompared() throws Exception {
        bloodPressure(owner.id(), ANCHOR.minusDays(2), null, "121", "75");
        bloodPressure(owner.id(), ANCHOR.minusDays(1), "HOME", "122", "76");
        long report = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, null, "136", "86")).id();
        var snapshot = mapper.readTree(reports.findById(report).orElseThrow().content());
        assertEquals("UNSPECIFIED", snapshot.path("context").asText());
        assertEquals(0, snapshot.path("interpretations").size());
        mvc.perform(get(EVIDENCE, report).session(ownerSession)).andExpect(status().isOk())
            .andExpect(jsonPath("$.current.context").value("UNSPECIFIED"))
            .andExpect(jsonPath("$.status").value("NO_COMPARABLE_HISTORY"))
            .andExpect(jsonPath("$.previous").doesNotExist());
    }

    @Test
    void assessmentSeparatesTheThreeStatesAndDoesNotExposeDataAcrossAccounts() throws Exception {
        long attention = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, "HOME", "142", "82")).id();
        long noFlag = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, "HOME", "115", "76")).id();
        long noSetting = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, null, "142", "82")).id();
        mvc.perform(get(SUMMARY, attention).session(ownerSession)).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.status").value("ATTENTION"))
            .andExpect(jsonPath("$.draftPreview").value(true))
            .andExpect(jsonPath("$.coverage.length()").value(2))
            .andExpect(jsonPath("$.coverage[0].assessed").value(true))
            .andExpect(jsonPath("$.coverage[1].assessed").value(true))
            .andExpect(jsonPath("$.evidence[0].ruleCode").value("BP_CATEGORY"))
            .andExpect(jsonPath("$.evidence[0].sourceUrl").isNotEmpty());
        mvc.perform(get(SUMMARY, noFlag).session(ownerSession)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("NO_FLAG_IN_REVIEWED_ITEMS"));
        mvc.perform(get(SUMMARY, noSetting).session(ownerSession)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("INSUFFICIENT"))
            .andExpect(jsonPath("$.reason").value("MISSING_MEASUREMENT_CONTEXT"))
            .andExpect(jsonPath("$.evidence").isEmpty());
        var doctor = syntheticUser("DOCTOR");
        reports.grant(attention, doctor.id());
        mvc.perform(get(SUMMARY, attention).session(login(doctor.email()))).andExpect(status().isForbidden());
        mvc.perform(get(SUMMARY, attention).session(login(syntheticUser("USER").email()))).andExpect(status().isNotFound());
        mvc.perform(get(SUMMARY, attention)).andExpect(status().isUnauthorized());
    }

    @Test
    void summaryMarksPartialCoverageAndIncompatibleConditions() throws Exception {
        var ldl = new IndicatorService.ValueInput(new BigDecimal("2.5"), "mmol/L");
        var tg = new IndicatorService.ValueInput(new BigDecimal("1.0"), "mmol/L");
        long ldlOnly = generation.generate(owner.id(), save(owner.id(), "LIPID", ANCHOR, "FASTING",
            Map.of("ldl_cholesterol", ldl))).id();
        long partial = generation.generate(owner.id(), save(owner.id(), "LIPID", ANCHOR, "FASTING",
            Map.of("ldl_cholesterol", ldl, "triglycerides", tg))).id();
        var elevatedTg = new IndicatorService.ValueInput(new BigDecimal("3.0"), "mmol/L");
        long partialAttention = generation.generate(owner.id(), save(owner.id(), "LIPID", ANCHOR, "FASTING",
            Map.of("ldl_cholesterol", ldl, "triglycerides", elevatedTg))).id();
        var glucose = new IndicatorService.ValueInput(new BigDecimal("6.8"), "mmol/L");
        long capillary = generation.generate(owner.id(), save(owner.id(), "GLUCOSE", ANCHOR, "CAPILLARY",
            Map.of("blood_glucose", glucose))).id();
        long lab = generation.generate(owner.id(), save(owner.id(), "GLUCOSE", ANCHOR, "FASTING_PLASMA",
            Map.of("blood_glucose", glucose))).id();
        mvc.perform(get(SUMMARY, ldlOnly).session(ownerSession)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("INSUFFICIENT"))
            .andExpect(jsonPath("$.coverage[0].code").value("ldl_cholesterol"))
            .andExpect(jsonPath("$.coverage[0].reason").value("NO_RULE_FOR_ITEM"));
        mvc.perform(get(SUMMARY, partial).session(ownerSession)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("INSUFFICIENT"))
            .andExpect(jsonPath("$.evidence[0].itemCodes[0]").value("triglycerides"));
        var attentionResult = mvc.perform(get(SUMMARY, partialAttention).session(ownerSession)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("ATTENTION"))
            .andReturn().getResponse().getContentAsByteArray();
        var flags = new java.util.HashMap<String, Boolean>();
        mapper.readTree(attentionResult).path("coverage").forEach(item ->
            flags.put(item.path("code").textValue(), item.path("assessed").booleanValue()));
        assertEquals(Map.of("ldl_cholesterol", false, "triglycerides", true), flags);
        mvc.perform(get(SUMMARY, capillary).session(ownerSession)).andExpect(status().isOk())
            .andExpect(jsonPath("$.reason").value("UNSUPPORTED_MEASUREMENT_CONTEXT"));
        mvc.perform(get(SUMMARY, lab).session(ownerSession)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("ATTENTION"));
    }

    @Test
    void oldSnapshotsAreReadUnchangedAndDraftRulesDoNotCrossIntoProd() throws Exception {
        var saved = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, "HOME", "115", "76"));
        var json = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(saved.content());
        var rule = (com.fasterxml.jackson.databind.node.ObjectNode) json.path("interpretations").get(0);
        rule.remove("finding");
        var legacy = reports.saveGenerated(owner.id(), UUID.randomUUID().toString(),
            saved.ruleVersion(), mapper.writeValueAsString(json));
        mvc.perform(get(SUMMARY, legacy.id()).session(ownerSession)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("NO_FLAG_IN_REVIEWED_ITEMS"));
        assertEquals(legacy.content(), reports.findById(legacy.id()).orElseThrow().content());

        rule.put("label", "未知规则文本");
        var unknown = reports.saveGenerated(owner.id(), UUID.randomUUID().toString(),
            saved.ruleVersion(), mapper.writeValueAsString(json));
        mvc.perform(get(SUMMARY, unknown.id()).session(ownerSession)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("INSUFFICIENT"))
            .andExpect(jsonPath("$.reason").value("NO_RECOGNIZED_FINDING"));

        var profile = new org.springframework.mock.env.MockEnvironment();
        profile.setActiveProfiles("prod", "dev");
        var production = new ReportAssessmentSummary(mapper, profile).summarize(saved);
        assertEquals(ReportAssessmentSummary.Reason.NO_ACTIVE_RULES, production.reason());
        assertEquals(false, production.draftPreview());
        assertEquals(java.util.List.of(), production.evidence());
    }

    @Test
    void archiveFiltersAssessmentBeforePagingAndStillChecksOwnership() throws Exception {
        String path = "/api/reports/archive";
        long first = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, "HOME", "145", "84")).id();
        long second = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, "HOME", "142", "81")).id();
        long noFlag = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, "HOME", "115", "75")).id();
        long missing = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, null, "145", "84")).id();
        var other = syntheticUser("USER");
        long privateReport = generation.generate(other.id(), bloodPressure(other.id(), ANCHOR, "HOME", "149", "85")).id();

        mvc.perform(get(path).session(ownerSession).param("size", "1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(missing));
        mvc.perform(get(path).session(ownerSession).param("assessmentStatus", "ATTENTION").param("size", "1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.assessmentStatus").value("ATTENTION"))
            .andExpect(jsonPath("$.total").value(2)).andExpect(jsonPath("$.items[0].id").value(second));
        mvc.perform(get(path).session(ownerSession).param("assessmentStatus", "ATTENTION").param("size", "1").param("page", "1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
            .andExpect(jsonPath("$.items[0].id").value(first));
        mvc.perform(get(path).session(ownerSession).param("assessmentStatus", "NO_FLAG_IN_REVIEWED_ITEMS"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].id").value(noFlag));
        mvc.perform(get(path).session(ownerSession).param("assessmentStatus", "INSUFFICIENT"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].id").value(missing));
        mvc.perform(get(path).session(ownerSession).param("assessmentStatus", "ATTENTION").param("category", "GLUCOSE"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mvc.perform(get(path).session(ownerSession).param("assessmentStatus", "ATTENTION")
                .param("reportId", Long.toString(privateReport)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mvc.perform(get(path).session(ownerSession).param("assessmentStatus", "healthy"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void toolAgentChecksRoleOwnershipCsrfAndReturnsOnlyAllowedEvidence() throws Exception {
        String path = "/api/reports/" + generation.generate(owner.id(),
            bloodPressure(owner.id(), ANCHOR, null, "125", "79")).id() + "/assistant/tools";
        var body = Map.of("focus", "RECORDS", "useModel", false);
        mvc.perform(preparationRequest(path, body)).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.planner").value("LOCAL"))
            .andExpect(jsonPath("$.steps[1].tool").value("COMPARABLE_HISTORY"))
            .andExpect(jsonPath("$.history.status").value("NOT_COMPARABLE"))
            .andExpect(jsonPath("$.history.previous").doesNotExist())
            .andExpect(jsonPath("$.current.systolic").value(125))
            .andExpect(jsonPath("$.current.ageYears").doesNotExist())
            .andExpect(jsonPath("$.current.pregnant").doesNotExist())
            .andExpect(jsonPath("$.checklist.length()").value(2));
        mvc.perform(preparationRequest(path, Map.of("focus", "REVIEW", "useModel", false)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.knowledge.passages.length()").value(2))
            .andExpect(jsonPath("$.history").doesNotExist());
        mvc.perform(preparationRequest(path, Map.of("focus", "REVIEW", "useModel", false, "reportId", 9)))
            .andExpect(status().isBadRequest());
        mvc.perform(post(path).session(ownerSession).contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsString(body))).andExpect(status().isForbidden());
        var stranger = login(syntheticUser("USER").email());
        var doctor = syntheticUser("DOCTOR");
        reports.grant(Long.parseLong(path.split("/")[3]), doctor.id());
        mvc.perform(sessionPost(path, stranger, body)).andExpect(status().isNotFound());
        mvc.perform(sessionPost(path, login(doctor.email()), body)).andExpect(status().isForbidden());
        mvc.perform(sessionPost(path, login(syntheticUser("MERCHANT").email()), body)).andExpect(status().isForbidden());
    }

    @Test
    void preparationRestoresAndInvalidatesAndStaleReviewIsRejected() throws Exception {
        long report = generation.generate(owner.id(), bloodPressure(owner.id(), ANCHOR, null, "125", "79")).id();
        String path = "/api/reports/" + report + "/assistant/preparation";
        var task = preparationPost(path, null);
        long id = task.path("id").asLong();
        assertEquals(id, preparationPost(path, null).path("id").asLong());
        String edit = path + "/" + id;
        task = preparationPost(edit, Map.of("action", "save", "revision", 1, "focus", "GENERAL"));
        task = preparationPost(edit, Map.of("action", "pause", "revision", task.path("revision").asInt()));
        mvc.perform(get(path).session(ownerSession)).andExpect(status().isOk()).andExpect(jsonPath("$.task.paused").value(true));
        task = preparationPost(edit, Map.of("action", "resume", "revision", task.path("revision").asInt()));
        task = preparationPost(edit, Map.of("action", "generate", "revision", task.path("revision").asInt()));
        assertEquals("REVIEW", task.path("state").asText());
        assertEquals("bp-basics-2026-11-19-v1", task.path("result").path("corpusVersion").asText());
        assertEquals(2, task.path("result").path("sources").size());
        int old = task.path("revision").asInt();
        task = preparationPost(edit, Map.of("action", "approve", "revision", old));
        assertEquals("APPROVED", task.path("state").asText());
        task = preparationPost(edit, Map.of("action", "save", "revision", task.path("revision").asInt(), "focus", "RECORDS"));
        assertEquals("READY", task.path("state").asText());
        assertEquals(true, task.path("result").isNull());
        mvc.perform(preparationRequest(edit, Map.of("action", "approve", "revision", old))).andExpect(status().isConflict());
        mvc.perform(get(path).session(login(syntheticUser("USER").email()))).andExpect(status().isNotFound());

        // Simulate a crashed runner whose lease has expired and whose attempts are exhausted.
        jdbc.update("UPDATE consultation_preparation SET state='RUNNING',deadline=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND,attempts=3 WHERE id=?", id);
        mvc.perform(get(path).session(ownerSession)).andExpect(status().isOk()).andExpect(jsonPath("$.task.state").value("FAILED"));
        mvc.perform(preparationRequest(edit, Map.of("action", "generate", "revision", task.path("revision").asInt())))
            .andExpect(status().isConflict());
        assertEquals("CANCELLED", preparationPost(edit, Map.of("action", "cancel", "revision", task.path("revision").asInt())).path("state").asText());
        assertEquals(false, id == preparationPost(path, null).path("id").asLong());
    }

    private com.fasterxml.jackson.databind.JsonNode preparationPost(String path, Map<String, ?> body) throws Exception {
        return mapper.readTree(mvc.perform(preparationRequest(path, body))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder preparationRequest(
        String path, Map<String, ?> body) throws Exception {
        return sessionPost(path, ownerSession, body);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder sessionPost(
        String path, MockHttpSession session, Map<String, ?> body) throws Exception {
        var csrf = mvc.perform(get("/api/auth/csrf").session(session)).andExpect(status().isOk()).andReturn().getResponse();
        String token = mapper.readTree(csrf.getContentAsString()).path("token").asText();
        var request = post(path).session(session).cookie(csrf.getCookie("XSRF-TOKEN")).header("X-XSRF-TOKEN", token);
        return body == null ? request : request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
    }

    private UserStore.User syntheticUser(String role) {
        String email = "agent-stage1-" + UUID.randomUUID() + "@example.invalid";
        users.create(email, encoder.encode(PASSWORD), role, "Agent test " + role);
        return users.findByEmail(email).orElseThrow();
    }

    private MockHttpSession login(String email) throws Exception {
        var csrf = mvc.perform(get("/api/auth/csrf")).andExpect(status().isOk()).andReturn().getResponse();
        String token = mapper.readTree(csrf.getContentAsString()).path("token").asText();
        return (MockHttpSession) mvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("email", email).param("password", PASSWORD)
                .cookie(csrf.getCookie("XSRF-TOKEN")).header("X-XSRF-TOKEN", token))
            .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
    }

    private String bloodPressure(long userId, LocalDateTime time, String context, String systolic, String diastolic) {
        return save(userId, "BP", time, context, Map.of(
            SYS, new IndicatorService.ValueInput(new BigDecimal(systolic), "mmHg"),
            DIA, new IndicatorService.ValueInput(new BigDecimal(diastolic), "mmHg")));
    }

    private String save(long userId, String category, LocalDateTime time, String context,
                        Map<String, IndicatorService.ValueInput> values) {
        var entry = indicatorService.prepare(new IndicatorService.EntryRequest(category, time, context, 22, false, values));
        indicators.save(userId, entry);
        return entry.entryId();
    }
}
