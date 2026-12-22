package demo;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
@RestController
@RequestMapping("/api")
public class MaintenanceApplication {
    private static final Map<String, List<String>> FIELDS = Map.of(
        "categories", List.of("name"),
        "equipment", List.of("category_id", "code", "name", "location"),
        "applications", List.of("equipment_id", "applicant", "reason"),
        "reports", List.of("equipment_id", "applicant", "content"),
        "repairs", List.of("report_id", "technician", "repaired_on", "content"),
        "news", List.of("title", "content"),
        "feedback", List.of("author", "content")
    );
    private final JdbcTemplate db;
    public MaintenanceApplication(JdbcTemplate db) { this.db = db; }
    public static void main(String[] args) { SpringApplication.run(MaintenanceApplication.class, args); }

    @GetMapping("/{module}")
    List<Map<String, Object>> list(@PathVariable String module) {
        fields(module);
        return db.queryForList("SELECT * FROM " + module + " ORDER BY id DESC");
    }

    @PostMapping("/{module}")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public void create(@PathVariable String module, @RequestBody Map<String, Object> input) {
        var columns = fields(module);
        var values = values(module, columns, input);
        if (module.equals("repairs")) {
            changed(db.update("UPDATE reports SET status='REPAIRED' WHERE id=? AND status='ACCEPTED'", values.get(0)),
                "reports", (Long) values.get(0));
        }
        String markers = String.join(",", Collections.nCopies(columns.size(), "?"));
        db.update("INSERT INTO " + module + " (" + String.join(",", columns) + ") VALUES (" + markers + ")", values.toArray());
    }

    @PutMapping("/{module}/{id}")
    void edit(@PathVariable String module, @PathVariable long id, @RequestBody Map<String, Object> input) {
        var columns = mutable(module);
        var args = values(module, columns, input);
        args.add(id);
        String assignments = String.join(",", columns.stream().map(c -> c + "=?").toList());
        changed(db.update("UPDATE " + module + " SET " + assignments + " WHERE id=?" + guard(module), args.toArray()), module, id);
    }

    @DeleteMapping("/{module}/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable String module, @PathVariable long id) {
        mutable(module);
        changed(db.update("DELETE FROM " + module + " WHERE id=?" + guard(module), id), module, id);
    }

    record Decision(Boolean approved, String opinion) {}
    @PostMapping("/applications/{id}/decision")
    void decide(@PathVariable long id, @RequestBody Decision input) {
        if (input.approved() == null) throw error(HttpStatus.BAD_REQUEST, "请选择审批结果");
        changed(db.update("UPDATE applications SET status=?,opinion=? WHERE id=? AND status='PENDING'",
            input.approved() ? "APPROVED" : "REJECTED", text(input.opinion(), 1500), id), "applications", id);
    }

    @PostMapping("/reports/{id}/accept")
    void accept(@PathVariable long id) {
        changed(db.update("UPDATE reports SET status='ACCEPTED' WHERE id=? AND status='PENDING'", id), "reports", id);
    }

    record Reply(String reply) {}
    @PostMapping("/feedback/{id}/reply")
    void reply(@PathVariable long id, @RequestBody Reply input) {
        changed(db.update("UPDATE feedback SET reply=? WHERE id=?", text(input.reply(), 1500), id), "feedback", id);
    }

    private List<String> fields(String module) {
        var columns = FIELDS.get(module);
        if (columns == null) throw error(HttpStatus.NOT_FOUND, "模块不存在");
        return columns;
    }

    private List<String> mutable(String module) {
        if (module.equals("repairs")) throw error(HttpStatus.METHOD_NOT_ALLOWED, "维修记录作为工单完成凭据保留");
        return fields(module);
    }

    private String guard(String module) {
        return switch (module) {
            case "applications", "reports" -> " AND status='PENDING'";
            case "feedback" -> " AND reply IS NULL";
            default -> "";
        };
    }

    private ArrayList<Object> values(String module, List<String> columns, Map<String, Object> input) {
        var result = new ArrayList<Object>();
        for (String field : columns) {
            Object value = input.get(field);
            result.add(switch (field) {
                case "category_id", "equipment_id", "report_id" -> identifier(value);
                case "repaired_on" -> date(value);
                case "code" -> text(value, 40);
                case "name" -> text(value, 120);
                case "applicant", "technician", "author" -> text(value, 80);
                case "title", "location" -> text(value, 150);
                default -> text(value, module.equals("news") ? 3000 : 1500);
            });
        }
        return result;
    }

    private long identifier(Object value) {
        try {
            long id = Long.parseLong(String.valueOf(value));
            if (id > 0) return id;
        } catch (NumberFormatException ignored) {}
        throw error(HttpStatus.BAD_REQUEST, "请选择有效的关联资料");
    }

    private LocalDate date(Object value) {
        try {
            LocalDate day = LocalDate.parse(String.valueOf(value));
            if (day.getYear() >= 1000 && day.getYear() <= 9999) return day;
        } catch (DateTimeParseException ignored) {}
        throw error(HttpStatus.BAD_REQUEST, "维修日期无效");
    }

    private String text(Object value, int limit) {
        if (value instanceof String text && !text.isBlank() && text.strip().length() <= limit) return text.strip();
        throw error(HttpStatus.BAD_REQUEST, "文本长度应在 1 到 " + limit + " 字符之间");
    }

    private void changed(int count, String module, long id) {
        if (count != 0) return;
        if (db.queryForList("SELECT id FROM " + module + " WHERE id=?", id).isEmpty()) throw error(HttpStatus.NOT_FOUND, "记录不存在");
        throw error(HttpStatus.CONFLICT, "当前状态不允许此操作");
    }

    private ResponseStatusException error(HttpStatus status, String message) { return new ResponseStatusException(status, message); }
    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> problem(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode()).body(Map.of("error", failure.getReason()));
    }
    @ExceptionHandler(DataIntegrityViolationException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> conflict() { return Map.of("error", "编号重复、关联资料不存在，或当前记录仍被引用"); }
}
