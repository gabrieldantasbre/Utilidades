import argparse
import csv
import os
import sys
from datetime import datetime
from pathlib import Path

from PySide6.QtCore import QLockFile, QSettings, QTime, QTimer, Qt
from PySide6.QtWidgets import (
    QAbstractItemView, QApplication, QComboBox, QDialog, QDialogButtonBox, QFileDialog,
    QFormLayout, QFrame, QHBoxLayout, QHeaderView, QLabel, QLineEdit, QListWidget,
    QListWidgetItem, QMainWindow, QMessageBox, QPlainTextEdit, QPushButton,
    QSpinBox, QStackedWidget, QTabWidget, QTableWidget, QTableWidgetItem, QTimeEdit, QVBoxLayout, QWidget,
)

from backend import LocalBackend
from legacy import load_backup


STATUSES = {
    "todo": "Pendências", "doing": "Em andamento",
    "reminder": "Lembretes", "history": "Concluídas",
}


def label(text, role=None):
    widget = QLabel(text)
    widget.setTextFormat(Qt.TextFormat.PlainText)
    if role:
        widget.setObjectName(role)
    return widget


def button(text, action, role=None):
    widget = QPushButton(text)
    widget.clicked.connect(action)
    if role:
        widget.setObjectName(role)
    return widget


def duration(seconds):
    minutes, seconds = divmod(max(0, seconds), 60)
    hours, minutes = divmod(minutes, 60)
    return f"{hours:02d}:{minutes:02d}:{seconds:02d}"


def timestamp(milliseconds, pattern="%d/%m/%Y %H:%M"):
    if milliseconds is None:
        return "—"
    return datetime.fromtimestamp(milliseconds / 1000).strftime(pattern)


def table(headers):
    widget = QTableWidget(0, len(headers))
    widget.setHorizontalHeaderLabels(headers)
    widget.verticalHeader().hide()
    widget.horizontalHeader().setSectionResizeMode(QHeaderView.ResizeMode.Stretch)
    widget.setEditTriggers(QAbstractItemView.EditTrigger.NoEditTriggers)
    widget.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
    widget.setAlternatingRowColors(True)
    return widget


def set_rows(widget, rows):
    widget.setRowCount(len(rows))
    for index, values in enumerate(rows):
        for column, value in enumerate(values):
            widget.setItem(index, column, QTableWidgetItem(value))


def csv_cell(value):
    text = str(value)
    if text.lstrip().startswith(("=", "+", "-", "@")) or text.startswith(("\t", "\r", "\n")):
        return "'" + text
    return text


class TaskDialog(QDialog):
    def __init__(self, parent, status, task):
        super().__init__(parent)
        self.setWindowTitle("Editar tarefa" if task else "Nova tarefa")
        self.setMinimumWidth(450)
        layout = QFormLayout(self)
        self.title = QLineEdit(task["title"] if task else "")
        self.notes = QPlainTextEdit(task["notes"] if task else "")
        self.status = QComboBox()
        for key, name in STATUSES.items():
            self.status.addItem(name, key)
        self.status.setCurrentIndex(self.status.findData(status))
        self.time = QLineEdit(task["time"] if task else "")
        self.time.setPlaceholderText("HH:mm (opcional)")
        layout.addRow("Título", self.title)
        layout.addRow("Anotações", self.notes)
        layout.addRow("Status", self.status)
        layout.addRow("Horário", self.time)
        controls = QDialogButtonBox()
        controls.addButton("Salvar", QDialogButtonBox.ButtonRole.AcceptRole)
        controls.addButton("Cancelar", QDialogButtonBox.ButtonRole.RejectRole)
        controls.accepted.connect(self.accept)
        controls.rejected.connect(self.reject)
        layout.addRow(controls)

    def values(self):
        return {
            "title": self.title.text().strip(), "notes": self.notes.toPlainText(),
            "status": self.status.currentData(), "time": self.time.text().strip(),
        }


class HistoryDetailDialog(QDialog):
    def __init__(self, parent, title, fields, observation, pauses, exclusion_message):
        super().__init__(parent)
        self.setWindowTitle(title)
        self.setMinimumWidth(550)
        self.exclude_requested = False
        layout = QVBoxLayout(self)
        layout.setContentsMargins(18, 16, 18, 16)
        layout.setSpacing(11)
        summary = QFormLayout()
        for caption, text in fields:
            summary.addRow(caption, label(text))
        layout.addLayout(summary)
        if pauses:
            layout.addWidget(label("Intervalos de pausa", "section"))
            entries = [
                timestamp(pause["start"], "%d/%m %H:%M:%S") + "  →  "
                + timestamp(pause["end"], "%d/%m %H:%M:%S")
                for pause in pauses
            ]
            timeline = QPlainTextEdit("\n".join(entries))
            timeline.setReadOnly(True)
            timeline.setAccessibleName("Intervalos de pausa")
            timeline.setFixedHeight(80)
            layout.addWidget(timeline)
        layout.addWidget(label("Observação das horas extras", "section"))
        self.observation = QPlainTextEdit(observation)
        self.observation.setPlaceholderText("Ex.: atendimento depois do expediente")
        self.observation.setAccessibleName("Observação das horas extras")
        self.observation.setFixedHeight(105)
        layout.addWidget(self.observation)
        controls = QDialogButtonBox()
        controls.addButton("Salvar observação", QDialogButtonBox.ButtonRole.AcceptRole)
        controls.addButton("Fechar", QDialogButtonBox.ButtonRole.RejectRole)
        if exclusion_message:
            exclude = controls.addButton("Excluir hora extra", QDialogButtonBox.ButtonRole.DestructiveRole)
            exclude.setObjectName("danger")
            exclude.clicked.connect(lambda: self.confirm_exclusion(exclusion_message))
        controls.accepted.connect(self.save)
        controls.rejected.connect(self.reject)
        layout.addWidget(controls)

    def save(self):
        if self.observation.document().characterCount() - 1 > 4000:
            QMessageBox.warning(self, "Observação", "A observação pode ter até 4.000 caracteres.")
            return
        self.accept()

    def confirm_exclusion(self, message):
        answer = QMessageBox.question(self, "Excluir hora extra", message,
                                      QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
                                      QMessageBox.StandardButton.No)
        if answer == QMessageBox.StandardButton.Yes:
            self.exclude_requested = True
            self.accept()


class PlannerWindow(QMainWindow):
    def __init__(self, database):
        super().__init__()
        self.setWindowTitle("Planner Pro")
        self.resize(1200, 800)
        self.setMinimumSize(960, 680)
        self.tasks = {}
        self.shift = None
        self.shifts = []
        self.extras = []
        self.lists = {}
        self.task_counts = {}
        self.actions = []
        self.ready = False
        self.busy = False
        self.clock_request_pending = False

        container = QWidget()
        self.setCentralWidget(container)
        layout = QHBoxLayout(container)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(0)

        sidebar = QFrame()
        sidebar.setObjectName("sidebar")
        sidebar.setFixedWidth(184)
        side = QVBoxLayout(sidebar)
        side.setContentsMargins(16, 25, 16, 18)
        side.setSpacing(8)
        side.addWidget(label("Planner Pro", "brand"))
        side.addSpacing(24)
        self.navigation = []
        for index, name in enumerate(("Quadro", "Histórico", "Ponto")):
            item = button(name, lambda _checked=False, index=index: self.show_page(index), "navigation")
            item.setCheckable(True)
            self.navigation.append(item)
            side.addWidget(item)
        side.addStretch()
        import_button = button("Importar dados", self.import_legacy, "sidebarAction")
        backup_button = button("Fazer backup", self.make_backup, "sidebarAction")
        self.actions.extend((import_button, backup_button))
        side.addWidget(import_button)
        side.addWidget(backup_button)
        layout.addWidget(sidebar)

        self.pages = QStackedWidget()
        layout.addWidget(self.pages, 1)
        self.pages.addWidget(self.board_page())
        self.pages.addWidget(self.history_page())
        self.pages.addWidget(self.clock_page())
        self.show_page(0)

        self.backend = LocalBackend(database, self)
        self.backend.ready.connect(self.connect_backend)
        self.backend.unavailable.connect(self.disconnect_backend)
        self.statusBar().showMessage("Iniciando o Planner…")
        self.update_actions()
        self.timer = QTimer(self)
        self.timer.timeout.connect(self.tick_clock)
        self.timer.start(1000)
        QTimer.singleShot(0, self.backend.start)

    def board_page(self):
        page = QWidget()
        layout = QVBoxLayout(page)
        layout.setContentsMargins(28, 25, 28, 22)
        layout.setSpacing(18)
        header = QHBoxLayout()
        header.addWidget(label("Meu quadro", "heading"), 1)
        self.search = QLineEdit()
        self.search.setPlaceholderText("Buscar tarefas")
        self.search.setClearButtonEnabled(True)
        self.search.setMaximumWidth(260)
        self.search.textChanged.connect(self.render_tasks)
        header.addWidget(self.search)
        add = button("Nova tarefa", lambda: self.edit_task("todo"), "primary")
        self.actions.append(add)
        header.addWidget(add)
        layout.addLayout(header)
        columns = QHBoxLayout()
        columns.setSpacing(12)
        for status in ("todo", "doing", "reminder"):
            columns.addWidget(self.task_panel(status), 1)
        layout.addLayout(columns, 1)
        footer_card = QFrame()
        footer_card.setObjectName("boardFooter")
        footer = QHBoxLayout(footer_card)
        footer.setContentsMargins(14, 9, 10, 9)
        self.shift_indicator = label("Nenhum turno em andamento", "subtle")
        footer.addWidget(self.shift_indicator, 1)
        footer.addWidget(button("Abrir ponto", lambda: self.show_page(2)))
        layout.addWidget(footer_card)
        return page

    def history_page(self):
        page = QWidget()
        layout = QVBoxLayout(page)
        layout.setContentsMargins(26, 24, 26, 20)
        layout.setSpacing(16)
        layout.addWidget(label("Histórico de tarefas", "heading"))
        layout.addWidget(self.task_panel("history"), 1)
        return page

    def task_panel(self, status):
        panel = QFrame()
        panel.setObjectName("card")
        layout = QVBoxLayout(panel)
        layout.setContentsMargins(13, 13, 13, 13)
        layout.setSpacing(10)
        header = QHBoxLayout()
        header.addWidget(label(STATUSES[status], "section"), 1)
        count = label("0", "count")
        count.setProperty("column", status)
        count.setAlignment(Qt.AlignmentFlag.AlignCenter)
        header.addWidget(count)
        self.task_counts[status] = count
        layout.addLayout(header)
        listing = QListWidget()
        listing.setWordWrap(True)
        listing.itemDoubleClicked.connect(
            lambda item: self.edit_task(status, item.data(Qt.ItemDataRole.UserRole))
        )
        self.lists[status] = listing
        layout.addWidget(listing, 1)
        toolbar = QHBoxLayout()
        action = {
            "todo": "Concluir", "doing": "Concluir", "reminder": "Marcar", "history": "Restaurar",
        }[status]
        check = button(action, lambda: self.check_task(status))
        edit = button("Editar", lambda: self.edit_selected(status))
        self.actions.extend((check, edit))
        toolbar.addWidget(check)
        toolbar.addWidget(edit)
        if status == "reminder":
            add = button("+", lambda: self.edit_task(status))
            add.setAccessibleName("Novo lembrete")
            self.actions.append(add)
            toolbar.addWidget(add)
        toolbar.addStretch()
        layout.addLayout(toolbar)
        return panel

    def clock_page(self):
        page = QWidget()
        layout = QVBoxLayout(page)
        layout.setContentsMargins(28, 25, 28, 22)
        layout.setSpacing(15)
        header = QHBoxLayout()
        header.addWidget(label("Registro de ponto", "heading"), 1)
        export = button("Exportar CSV", self.export_shifts)
        self.actions.append(export)
        header.addWidget(export)
        layout.addLayout(header)

        summary = QHBoxLayout()
        summary.setSpacing(14)
        live = QFrame()
        live.setObjectName("shiftPanel")
        content = QVBoxLayout(live)
        content.setContentsMargins(18, 16, 18, 16)
        content.setSpacing(9)
        live_header = QHBoxLayout()
        live_header.addWidget(label("Turno atual", "panelHeading"), 1)
        self.shift_state = label("Aguardando início", "shiftState")
        live_header.addWidget(self.shift_state)
        content.addLayout(live_header)
        self.started = label("Inicie um turno para registrar seu horário.", "panelSubtle")
        self.started.setWordWrap(True)
        content.addWidget(self.started)

        metrics = QHBoxLayout()
        metrics.setSpacing(9)
        values = []
        for caption in ("Trabalhado", "Tempo em pausa", "Hora extra estimada"):
            box = QFrame()
            box.setObjectName("metric")
            metric = QVBoxLayout(box)
            metric.setContentsMargins(10, 8, 10, 9)
            metric.setSpacing(4)
            metric.addWidget(label(caption, "panelSubtle"))
            value = label("00:00:00", "metricValue")
            metric.addWidget(value)
            values.append(value)
            metrics.addWidget(box, 1)
        self.elapsed, self.paused, self.overtime = values
        content.addLayout(metrics)

        controls = QHBoxLayout()
        controls.setSpacing(8)
        self.start = button("Iniciar turno", self.start_shift, "startShift")
        self.pause = button("Pausar", self.toggle_pause, "shiftControl")
        self.finish = button("Encerrar turno", self.finish_shift, "shiftControl")
        controls.addWidget(self.start)
        controls.addWidget(self.pause)
        controls.addWidget(self.finish)
        controls.addStretch()
        content.addLayout(controls)
        summary.addWidget(live, 7)

        settings = QFrame()
        settings.setObjectName("card")
        schedule_content = QVBoxLayout(settings)
        schedule_content.setContentsMargins(14, 14, 14, 14)
        schedule_content.setSpacing(9)
        schedule_content.addWidget(label("Horário do turno", "section"))
        schedule = QFormLayout()
        schedule.setHorizontalSpacing(10)
        schedule.setVerticalSpacing(5)
        preferences = QSettings()
        self.schedule_start = QTimeEdit(QTime.fromString(preferences.value("schedule/start", "15:00"), "HH:mm"))
        self.schedule_end = QTimeEdit(QTime.fromString(preferences.value("schedule/end", "22:00"), "HH:mm"))
        for field in (self.schedule_start, self.schedule_end):
            field.setDisplayFormat("HH:mm")
        self.schedule_pause = QSpinBox()
        self.schedule_pause.setRange(0, 1439)
        self.schedule_pause.setSuffix(" min")
        self.schedule_pause.setSpecialValueText("Sem pausa")
        self.schedule_pause.setValue(preferences.value("schedule/pauseMinutes", 60, type=int))
        schedule.addRow("Entrada prevista", self.schedule_start)
        schedule.addRow("Saída prevista", self.schedule_end)
        schedule.addRow("Pausa prevista", self.schedule_pause)
        schedule_content.addLayout(schedule)
        hint = label("O tempo trabalhado no intervalo previsto pode entrar como hora extra.", "subtle")
        hint.setWordWrap(True)
        schedule_content.addWidget(hint)
        schedule_content.addStretch()
        summary.addWidget(settings, 4)
        layout.addLayout(summary)

        self.shift_table = table(("Entrada", "Saída", "Trabalhado", "Pausa", "Hora extra"))
        self.extra_table = table(("Data", "Saída", "Hora extra"))
        self.point_history = QTabWidget()
        self.point_history.addTab(self.shift_table, "Turnos registrados")
        self.point_history.addTab(self.extra_table, "Horas extras do Planner web")
        self.detail_button = button("Abrir detalhes", self.open_selected_details)
        self.point_history.setCornerWidget(self.detail_button, Qt.Corner.TopRightCorner)
        self.point_history.currentChanged.connect(self.update_detail_button)
        self.shift_table.itemSelectionChanged.connect(self.update_detail_button)
        self.extra_table.itemSelectionChanged.connect(self.update_detail_button)
        self.shift_table.cellDoubleClicked.connect(lambda row, _column: self.open_shift_details(row))
        self.extra_table.cellDoubleClicked.connect(lambda row, _column: self.open_extra_details(row))
        layout.addWidget(self.point_history, 1)
        return page

    def show_page(self, index):
        self.pages.setCurrentIndex(index)
        for position, item in enumerate(self.navigation):
            item.setChecked(position == index)

    def connect_backend(self):
        self.ready = True
        self.refresh()

    def disconnect_backend(self, message):
        self.ready = False
        self.update_actions()
        self.statusBar().showMessage(message)

    def refresh(self):
        self.busy = True
        self.update_actions()

        def loaded(state, error):
            self.busy = False
            if error:
                self.statusBar().showMessage(error)
            else:
                self.tasks = {task["id"]: task for task in state["tasks"]}
                previous_shift = self.shift
                self.shift = state["activeShift"]
                self.shifts = state["shifts"]
                self.extras = state["legacyExtras"]
                self.render_tasks()
                self.render_clock()
                if self.shift:
                    self.schedule_start.setTime(QTime.fromString(self.shift["scheduledStart"], "HH:mm"))
                    self.schedule_end.setTime(QTime.fromString(self.shift["scheduledEnd"], "HH:mm"))
                    self.schedule_pause.setValue(self.shift["pauseMinutes"])
                elif previous_shift:
                    preferences = QSettings()
                    self.schedule_start.setTime(QTime.fromString(preferences.value("schedule/start", "15:00"), "HH:mm"))
                    self.schedule_end.setTime(QTime.fromString(preferences.value("schedule/end", "22:00"), "HH:mm"))
                    self.schedule_pause.setValue(preferences.value("schedule/pauseMinutes", 60, type=int))
                set_rows(self.shift_table, [self.shift_row(shift) for shift in self.shifts])
                set_rows(self.extra_table, [(row["date"], row["end"], row["duration"]) for row in self.extras])
                self.statusBar().showMessage("Pronto")
            self.update_actions()

        self.backend.request("GET", "state", None, loaded)

    def send(self, method, endpoint, payload=None, after=None, refresh=True):
        if not self.ready or self.busy:
            return
        self.busy = True
        self.update_actions()

        def completed(data, error):
            self.busy = False
            if error:
                self.update_actions()
                QMessageBox.warning(self, "Planner Pro", error)
            elif after:
                after(data)
            if refresh and self.ready:
                self.refresh()
            else:
                self.update_actions()

        self.backend.request(method, endpoint, payload, completed)

    def update_actions(self):
        enabled = self.ready and not self.busy
        for action in self.actions:
            action.setEnabled(enabled)
        self.start.setEnabled(enabled and self.shift is None)
        self.pause.setEnabled(enabled and self.shift is not None)
        self.finish.setEnabled(enabled and self.shift is not None)
        self.schedule_start.setEnabled(enabled and self.shift is None)
        self.schedule_end.setEnabled(enabled and self.shift is None)
        self.schedule_pause.setEnabled(enabled and self.shift is None)
        self.update_detail_button()

    def update_detail_button(self):
        active_table = self.point_history.currentWidget()
        self.detail_button.setEnabled(self.ready and not self.busy and active_table.currentRow() >= 0)

    def render_tasks(self):
        if "history" not in self.lists:
            return
        selected = {status: self.selected_task(status) for status in self.lists}
        for listing in self.lists.values():
            listing.clear()
        query = self.search.text().strip().casefold()
        for task in sorted(self.tasks.values(), key=lambda task: task["done"]):
            status = task["status"]
            if status != "history" and query and query not in (task["title"] + " " + task["notes"]).casefold():
                continue
            title = "✓ " + task["title"] if task["done"] and status == "reminder" else task["title"]
            detail = task["notes"].splitlines()[0] if task["notes"].strip() else ""
            if status == "history" and task["completedAt"] is not None:
                detail = timestamp(task["completedAt"])
            if task["time"]:
                detail = "  ·  ".join(filter(None, (task["time"], detail)))
            item = QListWidgetItem(title + ("\n" + detail if detail else ""))
            item.setData(Qt.ItemDataRole.UserRole, task["id"])
            listing = self.lists[status]
            listing.addItem(item)
            if task["id"] == selected[status]:
                listing.setCurrentItem(item)
        for status, listing in self.lists.items():
            self.task_counts[status].setText(str(listing.count()))

    def selected_task(self, status):
        item = self.lists[status].currentItem()
        return item.data(Qt.ItemDataRole.UserRole) if item else None

    def edit_selected(self, status):
        task_id = self.selected_task(status)
        if task_id is not None:
            self.edit_task(status, task_id)

    def edit_task(self, status, task_id=None):
        if not self.ready or self.busy:
            return
        task = self.tasks.get(task_id)
        if task_id is not None and task is None:
            return
        dialog = TaskDialog(self, status, task)
        if task:
            dialog.layout().addRow(button("Excluir", lambda: self.remove_task(dialog, task_id)))
        if dialog.exec() == QDialog.DialogCode.Accepted:
            self.send("POST" if task_id is None else "PUT",
                      "tasks" if task_id is None else f"tasks/{task_id}", dialog.values())

    def remove_task(self, dialog, task_id):
        answer = QMessageBox.question(dialog, "Excluir tarefa", "Excluir esta tarefa do Planner?",
                                      QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
                                      QMessageBox.StandardButton.No)
        if answer == QMessageBox.StandardButton.Yes:
            dialog.reject()
            self.send("POST", f"tasks/{task_id}/delete")

    def check_task(self, status):
        task_id = self.selected_task(status)
        if task_id is not None:
            self.send("POST", f"tasks/{task_id}/check")

    def start_shift(self):
        schedule = {
            "start": self.schedule_start.time().toString("HH:mm"),
            "end": self.schedule_end.time().toString("HH:mm"),
            "pauseMinutes": self.schedule_pause.value(),
        }

        def started(_shift):
            preferences = QSettings()
            preferences.setValue("schedule/start", schedule["start"])
            preferences.setValue("schedule/end", schedule["end"])
            preferences.setValue("schedule/pauseMinutes", schedule["pauseMinutes"])

        self.send("POST", "shifts/start", schedule, started)

    def finish_shift(self):
        if self.shift:
            self.send("POST", f"shifts/{self.shift['id']}/finish")

    def toggle_pause(self):
        if self.shift:
            action = "resume" if self.shift["pausedAt"] is not None else "pause"
            self.send("POST", f"shifts/{self.shift['id']}/{action}")

    def tick_clock(self):
        if not self.ready or self.busy or self.shift is None or self.clock_request_pending:
            return
        snapshot = self.shift
        self.clock_request_pending = True

        def updated(data, error):
            self.clock_request_pending = False
            if not error and self.ready and not self.busy and self.shift is snapshot:
                shift = data.get("shift")
                if shift is None or shift["pausedAt"] != snapshot["pausedAt"]:
                    self.refresh()
                else:
                    self.shift = shift
                    self.render_clock()

        self.backend.request("GET", "shifts/active", None, updated)

    def render_clock(self):
        shift = self.shift
        paused = shift is not None and shift["pausedAt"] is not None
        status = "Em pausa" if paused else "Em andamento" if shift else "Aguardando início"
        if self.shift_state.text() != status:
            self.shift_state.setText(status)
            self.shift_state.setProperty("paused", paused)
            self.shift_state.style().unpolish(self.shift_state)
            self.shift_state.style().polish(self.shift_state)
        self.pause.setText("Retomar" if paused else "Pausar")
        self.elapsed.setText(duration(shift["workedSeconds"] if shift else 0))
        self.paused.setText(duration(shift["pausedSeconds"] if shift else 0))
        self.overtime.setText(duration(shift["overtimeSeconds"] if shift else 0))
        if shift:
            self.started.setText(f"Entrada {timestamp(shift['startedAt'], '%H:%M')}  ·  "
                                 f"Saída prevista {timestamp(shift['expectedEnd'], '%d/%m às %H:%M')}")
            self.shift_indicator.setText(f"Turno {status.lower()}  ·  {self.elapsed.text()} trabalhados")
        else:
            self.started.setText("Inicie um turno para registrar seu horário.")
            self.shift_indicator.setText("Nenhum turno em andamento")

    @staticmethod
    def shift_row(shift):
        overtime = "—" if shift["overtimeExcluded"] else duration(shift["overtimeSeconds"])
        return (timestamp(shift["startedAt"]), timestamp(shift["endedAt"]),
                duration(shift["workedSeconds"]), duration(shift["pausedSeconds"]), overtime)

    def open_selected_details(self):
        if self.point_history.currentWidget() is self.shift_table:
            self.open_shift_details(self.shift_table.currentRow())
        else:
            self.open_extra_details(self.extra_table.currentRow())

    def open_shift_details(self, row):
        if not 0 <= row < len(self.shifts):
            return
        endpoint = f"shifts/{self.shifts[row]['id']}"

        def opened(details):
            shift = details["shift"]
            date_format = "%d/%m/%Y %H:%M:%S"
            overtime = ("Excluída" if shift["overtimeExcluded"]
                        else duration(shift["overtimeSeconds"]))
            fields = (
                ("Entrada registrada", timestamp(shift["startedAt"], date_format)),
                ("Saída registrada", timestamp(shift["endedAt"], date_format)),
                ("Horário previsto", f"{shift['scheduledStart']} às {shift['scheduledEnd']}"),
                ("Tempo trabalhado", duration(shift["workedSeconds"])),
                ("Tempo em pausa", duration(shift["pausedSeconds"])),
                ("Hora extra", overtime),
            )
            message = ("Excluir a hora extra deste turno? A entrada, a saída e as pausas ficam no histórico."
                       if shift["overtimeSeconds"] > 0 else None)
            self.edit_history_detail("Detalhes do turno", fields, shift["observation"], details["pauses"],
                                     message, endpoint, f"{endpoint}/overtime")

        self.send("GET", f"{endpoint}/details", after=opened, refresh=False)

    def open_extra_details(self, row):
        if not self.ready or self.busy or not 0 <= row < len(self.extras):
            return
        extra = self.extras[row]
        fields = (("Data", extra["date"]), ("Saída registrada", extra["end"]), ("Hora extra", extra["duration"]))
        endpoint = f"extras/{extra['id']}"
        self.edit_history_detail("Detalhes da hora extra", fields, extra["observation"], (),
                                 "Excluir esta hora extra do histórico e do CSV?", endpoint, endpoint)

    def edit_history_detail(self, title, fields, observation, pauses, message, endpoint, delete_endpoint):
        dialog = HistoryDetailDialog(self, title, fields, observation, pauses, message)
        if dialog.exec() != QDialog.DialogCode.Accepted:
            return
        if dialog.exclude_requested:
            self.send("DELETE", delete_endpoint)
        else:
            self.send("PUT", f"{endpoint}/observation", {"observation": dialog.observation.toPlainText()})

    def export_shifts(self):
        filename, _ = QFileDialog.getSaveFileName(self, "Exportar registro de ponto", "ponto.csv", "CSV (*.csv)")
        if not filename:
            return
        try:
            with Path(filename).open("w", newline="", encoding="utf-8-sig") as output:
                writer = csv.writer(output, delimiter=";")
                writer.writerow(("Origem", "Data", "Entrada", "Saída", "Trabalhado", "Pausa", "Hora extra", "Observação"))
                for shift in self.shifts:
                    row = self.shift_row(shift)
                    overtime = "" if shift["overtimeExcluded"] else row[-1]
                    writer.writerow(("Desktop", timestamp(shift["startedAt"], "%d/%m/%Y"), *row[:-1],
                                     overtime, csv_cell(shift["observation"])))
                for row in self.extras:
                    writer.writerow(("Planner web", csv_cell(row["date"]), "", csv_cell(row["end"]), "", "",
                                     csv_cell(row["duration"]), csv_cell(row["observation"])))
        except OSError as error:
            QMessageBox.warning(self, "Exportação", str(error))
        else:
            self.statusBar().showMessage("Relatório salvo.", 5000)

    def import_legacy(self):
        filename, _ = QFileDialog.getOpenFileName(self, "Importar dados do Planner web", "", "JSON (*.json)")
        if not filename:
            return
        try:
            payload = load_backup(Path(filename))
        except (OSError, ValueError) as error:
            QMessageBox.warning(self, "Importação", str(error))
            return

        def imported(result):
            detail = ("Este backup já foi importado." if result["alreadyImported"]
                      else f'{result["tasks"]} tarefas e {result["extras"]} registros de horas extras importados.')
            if result["activeShift"]:
                detail += "\nO turno ativo também foi importado."
            QMessageBox.information(self, "Importação", detail)

        self.send("POST", "import", payload, imported)

    def make_backup(self):
        self.send("POST", "backup", after=lambda result: QMessageBox.information(
            self, "Backup salvo", result["path"]), refresh=False)

    def closeEvent(self, event):
        self.backend.stop()
        super().closeEvent(event)


def main():
    default = Path(os.environ.get("LOCALAPPDATA", str(Path.home()))) / "PlannerPro"
    parser = argparse.ArgumentParser(description="Planner Pro para Windows")
    parser.add_argument("--data-dir", type=Path, default=default)
    args = parser.parse_args()
    app = QApplication([sys.argv[0]])
    app.setOrganizationName("PlannerPro")
    app.setApplicationName("PlannerPro")
    args.data_dir.mkdir(parents=True, exist_ok=True)
    lock = QLockFile(str(args.data_dir / "planner.lock"))
    lock.setStaleLockTime(0)
    if not lock.tryLock(0):
        QMessageBox.information(None, "Planner Pro", "O Planner já está aberto ou a pasta está inacessível.")
        return 1
    app.setStyle("Fusion")
    app.setStyleSheet(Path(__file__).with_name("style.qss").read_text(encoding="utf-8"))
    window = PlannerWindow(args.data_dir / "planner.sqlite3")
    window.show()
    result = app.exec()
    lock.unlock()
    return result


if __name__ == "__main__":
    sys.exit(main())
