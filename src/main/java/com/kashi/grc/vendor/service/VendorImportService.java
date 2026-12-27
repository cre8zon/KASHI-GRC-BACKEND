package com.kashi.grc.vendor.service;

import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.security.PermissionGate;
import com.kashi.grc.common.util.UtilityService;
import com.kashi.grc.usermanagement.domain.RoleSide;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.usermanagement.dto.request.UserCreateRequest;
import com.kashi.grc.usermanagement.repository.RoleRepository;
import com.kashi.grc.usermanagement.repository.UserRepository;
import com.kashi.grc.usermanagement.service.user.UserService;
import com.kashi.grc.vendor.domain.Vendor;
import com.kashi.grc.vendor.domain.VendorTier;
import com.kashi.grc.vendor.repository.VendorRepository;
import com.opencsv.CSVReader;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Bulk vendor import — register many vendors at once from a spreadsheet.
 *
 * ── WHAT AN IMPORTED ROW BECOMES ──────────────────────────────────────────
 * A registered vendor: saved as ACTIVE, risk-scored exactly as onboarding
 * scores it, and placed in a tier (the Tier column if it names one of this
 * organisation's tiers, otherwise derived from the score — VendorTierResolver).
 * NO assessment is started and NO email is sent. Assessments are started
 * later, for one vendor or a selection (VendorAssessmentStartService).
 *
 * If the row names a contact, that person is created as the vendor's contact
 * user (VENDOR_VRM, as onboarding does) without a welcome email; they are
 * invited when their vendor's assessment starts. A vendor with no contact can
 * be given one later on its page.
 *
 * ── PREVIEW, THEN IMPORT ──────────────────────────────────────────────────
 * preview() parses and validates without writing anything, so the person sees
 * every row's outcome — errors to fix, warnings to accept — before committing.
 * importFile() validates the same way again (the file is re-sent; nothing is
 * held between the two calls) and writes the rows without errors, each in its
 * own transaction: one bad row never undoes the rest.
 *
 * CSV (UTF-8) or Excel (.xlsx, first sheet). Headers are matched loosely —
 * "Vendor name", "vendor_name" and "Name" are the same column.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VendorImportService {

    private static final String[] MANAGE_PERMS = {"vendor.lifecycle"};
    public static final int MAX_ROWS = 1000;
    private static final long MAX_BYTES = 5L * 1024 * 1024;
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    static final Set<String> DATA_ACCESS    = Set.of("NONE", "PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED");
    static final Set<String> CLASSIFICATION = Set.of("LOW", "MEDIUM", "HIGH", "CRITICAL");
    static final Set<String> CRITICALITY    = Set.of("LOW", "MEDIUM", "HIGH", "MISSION_CRITICAL");

    /** Template columns, in order. */
    public static final List<String> COLUMNS = List.of(
            "Vendor name", "Legal name", "Registration number", "Country", "Industry", "Website",
            "Services provided", "Data access level", "Risk classification", "Criticality", "Tier",
            "Contact first name", "Contact last name", "Contact email", "Contact job title",
            "Category", "Trust centre URL", "Business owner email", "Security owner email");

    private static final Map<String, String> HEADER_ALIASES = Map.ofEntries(
            Map.entry("vendorname", "name"), Map.entry("name", "name"), Map.entry("vendor", "name"),
            Map.entry("legalname", "legalName"),
            Map.entry("registrationnumber", "registrationNumber"), Map.entry("registrationno", "registrationNumber"),
            Map.entry("cin", "registrationNumber"), Map.entry("gstin", "registrationNumber"),
            Map.entry("country", "country"),
            Map.entry("industry", "industry"),
            Map.entry("website", "website"), Map.entry("url", "website"),
            Map.entry("servicesprovided", "servicesProvided"), Map.entry("services", "servicesProvided"),
            Map.entry("dataaccesslevel", "dataAccessLevel"), Map.entry("dataaccess", "dataAccessLevel"),
            Map.entry("riskclassification", "riskClassification"), Map.entry("risklevel", "riskClassification"),
            Map.entry("criticality", "criticality"),
            Map.entry("tier", "tier"), Map.entry("vendortier", "tier"),
            Map.entry("contactfirstname", "contactFirstName"), Map.entry("firstname", "contactFirstName"),
            Map.entry("contactlastname", "contactLastName"), Map.entry("lastname", "contactLastName"),
            Map.entry("contactemail", "contactEmail"), Map.entry("email", "contactEmail"),
            Map.entry("primarycontactemail", "contactEmail"),
            Map.entry("contactjobtitle", "contactJobTitle"), Map.entry("jobtitle", "contactJobTitle"),
            Map.entry("category", "category"), Map.entry("vendorcategory", "category"),
            Map.entry("trustcentreurl", "trustCenterUrl"), Map.entry("trustcenterurl", "trustCenterUrl"),
            Map.entry("trustcentre", "trustCenterUrl"), Map.entry("trustcenter", "trustCenterUrl"),
            Map.entry("businessowneremail", "businessOwnerEmail"), Map.entry("businessowner", "businessOwnerEmail"),
            Map.entry("securityowneremail", "securityOwnerEmail"), Map.entry("securityowner", "securityOwnerEmail"));

    private final VendorRepository   vendorRepository;
    private final VendorRiskService  riskService;
    private final VendorTierResolver tierResolver;
    private final UserService        userService;
    private final UserRepository     userRepository;
    private final VendorProfileService profileService;
    private final com.kashi.grc.vendor.library.service.VendorLibraryService libraryService;
    private final RoleRepository     roleRepository;
    private final UtilityService     utilityService;
    private final PermissionGate     permissionGate;
    private final PlatformTransactionManager txManager;

    /** One spreadsheet row after validation. */
    public static final class Row {
        public int rowNumber;
        public final Map<String, String> v = new LinkedHashMap<>();
        public final List<String> errors = new ArrayList<>();
        public final List<String> warnings = new ArrayList<>();
        public BigDecimal riskScore;
        public VendorTier tier;
        /** Organisation users named as owners, resolved from their emails. */
        public Long businessOwnerId, securityOwnerId;
        String get(String k) { return v.get(k); }
    }

    // ── preview ───────────────────────────────────────────────────────────

    public Map<String, Object> preview(MultipartFile file) {
        permissionGate.require(MANAGE_PERMS);
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        List<Row> rows = validate(parse(file), tenantId);
        Map<String, Object> out = summary(rows);
        out.put("rows", rows.stream().map(VendorImportService::view).toList());
        return out;
    }

    // ── import ────────────────────────────────────────────────────────────

    public Map<String, Object> importFile(MultipartFile file) {
        permissionGate.require(MANAGE_PERMS);
        Long tenantId = utilityService.getLoggedInDataContext().getTenantId();
        List<Row> rows = validate(parse(file), tenantId);

        Long vrmRoleId = roleRepository.findByNameAndSide("VENDOR_VRM", RoleSide.VENDOR)
                .map(com.kashi.grc.usermanagement.domain.Role::getId).orElse(null);

        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        int created = 0, contacts = 0;
        List<Map<String, Object>> failed = new ArrayList<>();
        List<Long> vendorIds = new ArrayList<>();
        for (Row r : rows) {
            if (!r.errors.isEmpty()) continue;
            boolean wantsContact = has(r.get("contactEmail"));
            if (wantsContact && vrmRoleId == null) {
                r.warnings.add("Contact not created: the VENDOR_VRM role is missing.");
            }
            try {
                Long[] ids = tx.execute(s -> writeRow(r, tenantId, wantsContact ? vrmRoleId : null));
                created++;
                if (ids != null && ids[1] != null) contacts++;
                if (ids != null) vendorIds.add(ids[0]);
            } catch (Exception e) {
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("row", r.rowNumber);
                f.put("name", r.get("name"));
                f.put("error", e.getMessage() == null ? "Unexpected error" : e.getMessage());
                failed.add(f);
                log.warn("[VENDOR-IMPORT] row {} failed: {}", r.rowNumber, e.getMessage());
            }
        }
        long rejected = rows.stream().filter(r -> !r.errors.isEmpty()).count();
        log.info("[VENDOR-IMPORT] tenant={} | rows={} | created={} | contacts={} | rejected={} | failed={}",
                tenantId, rows.size(), created, contacts, rejected, failed.size());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalRows", rows.size());
        out.put("created", created);
        out.put("contactsCreated", contacts);
        out.put("rejected", rejected);
        out.put("failed", failed);
        out.put("vendorIds", vendorIds);
        return out;
    }

    /** {vendorId, contactUserId or null} */
    private Long[] writeRow(Row r, Long tenantId, Long vrmRoleId) {
        String reg = r.get("registrationNumber");
        Vendor v = Vendor.builder()
                .tenantId(tenantId)
                .name(r.get("name"))
                .legalName(r.get("legalName"))
                .registrationNumber(has(reg) ? reg : null)
                .country(r.get("country"))
                .industry(r.get("industry"))
                .website(r.get("website"))
                .servicesProvided(r.get("servicesProvided"))
                .dataAccessLevel(r.get("dataAccessLevel"))
                .riskClassification(r.get("riskClassification"))
                .criticality(r.get("criticality"))
                .primaryContactEmail(has(r.get("contactEmail")) ? r.get("contactEmail").toLowerCase() : null)
                .tierId(r.tier != null ? r.tier.getId() : null)
                .currentRiskScore(r.riskScore)
                .status("ACTIVE")
                .businessOwnerId(r.businessOwnerId)
                .securityOwnerId(r.securityOwnerId)
                .build();
        Map<String, Object> profile = new HashMap<>();
        profile.put("category", r.get("category"));
        profile.put("trustCenterUrl", r.get("trustCenterUrl"));
        try {
            profileService.apply(v, profile);
        } catch (BusinessException e) {
            v.setTrustCenterUrl(null);                  // a bad URL never blocks the vendor itself
        }
        try {
            libraryService.linkOnOnboarding(v, null);       // match by website; a draft entry otherwise
        } catch (RuntimeException e) {
            log.debug("[VENDOR-IMPORT] library link skipped for {}: {}", v.getName(), e.getMessage());
        }
        profileService.applyDefaults(v);
        vendorRepository.save(v);

        Long contactId = null;
        if (vrmRoleId != null && has(r.get("contactEmail"))) {
            UserCreateRequest u = new UserCreateRequest();
            u.setEmail(r.get("contactEmail").toLowerCase());
            u.setFirstName(r.get("contactFirstName"));
            u.setLastName(r.get("contactLastName"));
            u.setJobTitle(r.get("contactJobTitle"));
            u.setVendorId(v.getId());
            u.setTenantId(tenantId);
            u.setRoleIds(Set.of(vrmRoleId));
            u.setSendWelcomeEmail(false);          // invited when the assessment starts
            contactId = userService.createUser(u).getUserId();
        }
        return new Long[]{v.getId(), contactId};
    }

    // ── validation ────────────────────────────────────────────────────────

    private List<Row> validate(List<Row> rows, Long tenantId) {
        Set<String> existingNames = vendorRepository.lowerCaseNames(tenantId);
        Set<String> existingRegs  = vendorRepository.registrationNumbers(tenantId);
        Set<String> seenNames = new HashSet<>(), seenRegs = new HashSet<>(), seenEmails = new HashSet<>();

        for (Row r : rows) {
            String name = r.get("name");
            if (!has(name)) r.errors.add("Vendor name is required.");
            else {
                String key = name.toLowerCase();
                if (existingNames.contains(key)) r.errors.add("A vendor called \"" + name + "\" already exists.");
                else if (!seenNames.add(key)) r.errors.add("\"" + name + "\" appears more than once in this file.");
            }
            String reg = r.get("registrationNumber");
            if (has(reg)) {
                String k = reg.toLowerCase();
                if (existingRegs.contains(k)) r.errors.add("Registration number " + reg + " is already used by another vendor.");
                else if (!seenRegs.add(k)) r.errors.add("Registration number " + reg + " appears more than once in this file.");
            }

            normalise(r, "dataAccessLevel", DATA_ACCESS, "Data access level", Map.of());
            normalise(r, "riskClassification", CLASSIFICATION, "Risk classification", Map.of());
            normalise(r, "criticality", CRITICALITY, "Criticality", Map.of("CRITICAL", "MISSION_CRITICAL"));
            if (!has(r.get("dataAccessLevel")) || !has(r.get("riskClassification")) || !has(r.get("criticality"))) {
                r.warnings.add("Risk score is partial — data access level, risk classification and criticality all feed it.");
            }

            r.riskScore = riskService.calculate(tenantId, r.get("dataAccessLevel"), r.get("riskClassification"),
                    r.get("criticality"), r.get("industry"), null);
            if (has(r.get("tier"))) {
                Optional<VendorTier> t = tierResolver.byName(tenantId, r.get("tier"));
                if (t.isPresent()) r.tier = t.get();
                else r.warnings.add("No tier called \"" + r.get("tier") + "\" — the tier will follow the risk score.");
            }
            if (r.tier == null) {
                Vendor probe = Vendor.builder().tenantId(tenantId).currentRiskScore(r.riskScore).build();
                r.tier = tierResolver.tierOf(probe).orElse(null);
            }

            r.businessOwnerId = ownerByEmail(r, "businessOwnerEmail", "Business owner", tenantId);
            r.securityOwnerId = ownerByEmail(r, "securityOwnerEmail", "Security owner", tenantId);

            String email = r.get("contactEmail");
            if (has(email)) {
                String e = email.toLowerCase();
                if (!EMAIL.matcher(e).matches()) r.errors.add("Contact email " + email + " is not a valid address.");
                else if (!has(r.get("contactFirstName")) || !has(r.get("contactLastName"))) {
                    r.errors.add("Contact first and last name are needed with a contact email.");
                } else if (!seenEmails.add(e)) {
                    r.errors.add("Contact email " + email + " appears more than once in this file.");
                } else if (userRepository.existsByEmailAndIsDeletedFalse(e)) {
                    r.errors.add(email + " already has a KashiGuard account — use a different contact email.");
                }
            } else if (has(r.get("contactFirstName")) || has(r.get("contactLastName"))) {
                r.warnings.add("Contact name given without an email — no contact will be created.");
            } else {
                r.warnings.add("No contact — add one on the vendor's page before starting its assessment.");
            }
        }
        return rows;
    }

    /** An organisation user of this tenant, by email; a warning (not an error) when there is none. */
    private Long ownerByEmail(Row r, String key, String label, Long tenantId) {
        String email = r.get(key);
        if (!has(email)) return null;
        Optional<User> u = userRepository.findByEmailAndIsDeletedFalse(email.trim().toLowerCase());
        if (u.isPresent() && tenantId.equals(u.get().getTenantId()) && u.get().getVendorId() == null) return u.get().getId();
        r.warnings.add(label + " " + email + " is not a user of your organisation — left empty.");
        return null;
    }

    private static void normalise(Row r, String key, Set<String> allowed, String label, Map<String, String> synonyms) {
        String raw = r.get(key);
        if (!has(raw)) { r.v.put(key, null); return; }
        String n = raw.trim().toUpperCase().replace(' ', '_').replace('-', '_');
        n = synonyms.getOrDefault(n, n);
        if (allowed.contains(n)) r.v.put(key, n);
        else {
            r.errors.add(label + " \"" + raw + "\" is not one of " + String.join(", ", new TreeSet<>(allowed)).toLowerCase() + ".");
            r.v.put(key, null);
        }
    }

    // ── parsing ───────────────────────────────────────────────────────────

    private List<Row> parse(MultipartFile file) {
        if (file == null || file.isEmpty()) throw new BusinessException("IMPORT_FILE_EMPTY", "Choose a CSV or Excel file.");
        if (file.getSize() > MAX_BYTES) throw new BusinessException("IMPORT_FILE_TOO_LARGE", "The file is larger than 5 MB.");
        String name = Optional.ofNullable(file.getOriginalFilename()).orElse("").toLowerCase();
        List<String[]> table;
        try (InputStream in = file.getInputStream()) {
            if (name.endsWith(".xlsx") || name.endsWith(".xls")) table = readExcel(in);
            else if (name.endsWith(".csv") || name.endsWith(".txt")) table = readCsv(in);
            else throw new BusinessException("IMPORT_FILE_TYPE", "Use a .csv or .xlsx file.");
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("IMPORT_FILE_UNREADABLE",
                    "The file couldn't be read: " + e.getMessage(), HttpStatus.UNPROCESSABLE_ENTITY);
        }
        if (table.isEmpty()) throw new BusinessException("IMPORT_FILE_EMPTY", "The file has no rows.");

        String[] header = table.get(0);
        String[] keys = new String[header.length];
        boolean hasName = false;
        for (int i = 0; i < header.length; i++) {
            String h = header[i] == null ? "" : header[i].toLowerCase().replaceAll("[^a-z0-9]", "");
            keys[i] = HEADER_ALIASES.get(h);
            if ("name".equals(keys[i])) hasName = true;
        }
        if (!hasName) {
            throw new BusinessException("IMPORT_NO_NAME_COLUMN",
                    "The first row must be the column headings, including \"Vendor name\". Download the template to start from.");
        }
        if (table.size() - 1 > MAX_ROWS) {
            throw new BusinessException("IMPORT_TOO_MANY_ROWS", "Import at most " + MAX_ROWS + " vendors per file.");
        }

        List<Row> rows = new ArrayList<>();
        for (int r = 1; r < table.size(); r++) {
            String[] cells = table.get(r);
            Row row = new Row();
            row.rowNumber = r + 1;                    // spreadsheet row number, header is row 1
            for (int c = 0; c < keys.length; c++) {
                if (keys[c] == null) continue;
                String val = c < cells.length && cells[c] != null ? cells[c].trim() : "";
                if (!val.isEmpty() && !row.v.containsKey(keys[c])) row.v.put(keys[c], cap(val, keys[c]));
            }
            if (row.v.values().stream().allMatch(s -> s == null || s.isBlank())) continue;   // blank line
            rows.add(row);
        }
        return rows;
    }

    private static String cap(String v, String key) {
        int max = "servicesProvided".equals(key) ? 5000 : 255;
        return v.length() > max ? v.substring(0, max) : v;
    }

    private static List<String[]> readCsv(InputStream in) throws Exception {
        List<String[]> rows = new ArrayList<>();
        try (CSVReader reader = new CSVReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String[] row;
            boolean first = true;
            while ((row = reader.readNext()) != null) {
                if (first && row.length > 0 && row[0] != null && row[0].startsWith("\uFEFF")) row[0] = row[0].substring(1);
                first = false;
                rows.add(row);
            }
        }
        return rows;
    }

    private static List<String[]> readExcel(InputStream in) throws Exception {
        List<String[]> rows = new ArrayList<>();
        try (Workbook wb = WorkbookFactory.create(in)) {
            Sheet sheet = wb.getSheetAt(0);
            DataFormatter fmt = new DataFormatter();
            int width = 0;
            for (Row0 r : rowsOf(sheet)) width = Math.max(width, r.row().getLastCellNum());
            for (Row0 r : rowsOf(sheet)) {
                String[] cells = new String[Math.max(width, 0)];
                for (int c = 0; c < cells.length; c++) {
                    Cell cell = r.row().getCell(c);
                    cells[c] = cell == null ? "" : fmt.formatCellValue(cell);
                }
                rows.add(cells);
                if (rows.size() > MAX_ROWS + 1) break;
            }
        }
        return rows;
    }

    private record Row0(org.apache.poi.ss.usermodel.Row row) {}

    private static List<Row0> rowsOf(Sheet sheet) {
        List<Row0> out = new ArrayList<>();
        for (org.apache.poi.ss.usermodel.Row r : sheet) out.add(new Row0(r));
        return out;
    }

    // ── template ──────────────────────────────────────────────────────────

    /** A CSV with the headings and two example rows (delete them before importing). */
    public String templateCsv() {
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append(String.join(",", COLUMNS)).append("\r\n");
        sb.append("Example Cloud Hosting Pvt Ltd,Example Cloud Hosting Private Limited,U72900KA2015PTC000001,India,Technology,https://example.com,")
          .append("\"Hosting, CDN\",CONFIDENTIAL,HIGH,MISSION_CRITICAL,,Asha,Rao,asha.rao@example.com,Security Lead,")
          .append("CLOUD_INFRASTRUCTURE,https://trust.example.com,,\r\n");
        sb.append("Example Support Services,,,India,Other,,Customer support,INTERNAL,MEDIUM,MEDIUM,,,,,,PROFESSIONAL_SERVICES,,,\r\n");
        return sb.toString();
    }

    // ── views ─────────────────────────────────────────────────────────────

    private static Map<String, Object> summary(List<Row> rows) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalRows", rows.size());
        m.put("ready", rows.stream().filter(r -> r.errors.isEmpty()).count());
        m.put("withWarnings", rows.stream().filter(r -> r.errors.isEmpty() && !r.warnings.isEmpty()).count());
        m.put("withErrors", rows.stream().filter(r -> !r.errors.isEmpty()).count());
        return m;
    }

    private static Map<String, Object> view(Row r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("row", r.rowNumber);
        m.put("name", r.get("name"));
        m.put("country", r.get("country"));
        m.put("industry", r.get("industry"));
        m.put("dataAccessLevel", r.get("dataAccessLevel"));
        m.put("riskClassification", r.get("riskClassification"));
        m.put("criticality", r.get("criticality"));
        m.put("riskScore", r.riskScore);
        m.put("tierName", r.tier != null ? r.tier.getTierName() : null);
        m.put("contactEmail", r.get("contactEmail"));
        m.put("status", !r.errors.isEmpty() ? "ERROR" : !r.warnings.isEmpty() ? "WARNING" : "OK");
        m.put("errors", r.errors);
        m.put("warnings", r.warnings);
        return m;
    }

    private static boolean has(String s) { return s != null && !s.isBlank(); }
}
