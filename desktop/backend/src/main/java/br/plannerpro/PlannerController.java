package br.plannerpro;

import java.sql.SQLException;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
class PlannerController {
    private final PlannerStore store;
    record ObservationInput(String observation) {}

    PlannerController(PlannerStore store) {
        this.store = store;
    }

    @GetMapping("/state")
    PlannerStore.State state() throws SQLException {
        return store.state();
    }

    @PostMapping("/tasks")
    PlannerStore.Task createTask(@RequestBody PlannerStore.TaskInput input) throws SQLException {
        return store.saveTask(null, input);
    }

    @PutMapping("/tasks/{id}")
    PlannerStore.Task editTask(@PathVariable long id, @RequestBody PlannerStore.TaskInput input)
            throws SQLException {
        return store.saveTask(id, input);
    }

    @PostMapping("/tasks/{id}/check")
    void checkTask(@PathVariable long id) throws SQLException {
        store.checkTask(id);
    }

    @PostMapping("/tasks/{id}/delete")
    void deleteTask(@PathVariable long id) throws SQLException {
        store.deleteTask(id);
    }

    @PostMapping("/shifts/start")
    PlannerStore.Shift start(@RequestBody PlannerStore.Schedule schedule) throws SQLException {
        return store.startShift(schedule);
    }

    @GetMapping("/shifts/active")
    Map<String, PlannerStore.Shift> activeShift() throws SQLException {
        var shift = store.activeShift();
        return shift == null ? Map.of() : Map.of("shift", shift);
    }

    @PostMapping("/shifts/{id}/pause")
    PlannerStore.Shift pause(@PathVariable long id) throws SQLException {
        return store.changeShift(id, PlannerStore.ShiftAction.PAUSE);
    }

    @PostMapping("/shifts/{id}/resume")
    PlannerStore.Shift resume(@PathVariable long id) throws SQLException {
        return store.changeShift(id, PlannerStore.ShiftAction.RESUME);
    }

    @PostMapping("/shifts/{id}/finish")
    PlannerStore.Shift finish(@PathVariable long id) throws SQLException {
        return store.finishShift(id);
    }

    @GetMapping("/shifts/{id}/details")
    PlannerStore.ShiftDetails shiftDetails(@PathVariable long id) throws SQLException {
        return store.shiftDetails(id);
    }

    @PutMapping("/shifts/{id}/observation")
    void saveShiftObservation(@PathVariable long id, @RequestBody ObservationInput input) throws SQLException {
        store.saveShiftObservation(id, input.observation());
    }

    @DeleteMapping("/shifts/{id}/overtime")
    void excludeShiftOvertime(@PathVariable long id) throws SQLException {
        store.excludeShiftOvertime(id);
    }

    @PutMapping("/extras/{id}/observation")
    void saveExtraObservation(@PathVariable long id, @RequestBody ObservationInput input) throws SQLException {
        store.saveExtraObservation(id, input.observation());
    }

    @DeleteMapping("/extras/{id}")
    void excludeExtra(@PathVariable long id) throws SQLException {
        store.excludeLegacyExtra(id);
    }

    @PostMapping("/import")
    PlannerStore.ImportResult importLegacy(@RequestBody LegacyBackup backup) throws SQLException {
        return store.importLegacy(backup);
    }

    @PostMapping("/backup")
    Map<String, String> backup() throws Exception {
        return Map.of("path", store.backup().toString());
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> invalidRequest(Exception error) {
        return Map.of("message", error instanceof IllegalArgumentException
                ? error.getMessage() : "Confira o formato dos dados e tente novamente.");
    }

    @ExceptionHandler(IllegalStateException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> conflict(IllegalStateException error) {
        return Map.of("message", error.getMessage());
    }
}
