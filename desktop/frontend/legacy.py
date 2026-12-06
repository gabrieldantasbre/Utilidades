import hashlib
import json
from collections import Counter


def _digest(data):
    encoded = json.dumps(data, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(encoded.encode("utf-8")).hexdigest()


def load_backup(path):
    document = json.loads(path.read_text(encoding="utf-8-sig"))
    if not isinstance(document, dict) or document.get("format") != "planner-local-storage-v1":
        raise ValueError("Selecione um backup de dados do Planner web.")
    storage = document.get("storage")
    defaults = {"myPlannerTasks": [], "plannerExtraHours": [], "plannerWorkData": None}
    if not isinstance(storage, dict) or not (storage.keys() & defaults.keys()):
        raise ValueError("Nenhum dado do Planner foi encontrado no arquivo.")

    try:
        data = {
            key: json.loads(storage[key]) if key in storage else fallback
            for key, fallback in defaults.items()
        }
        tasks = data["myPlannerTasks"]
        extras = data["plannerExtraHours"]
        work = data["plannerWorkData"]
        if not isinstance(tasks, list) or not isinstance(extras, list):
            raise ValueError
        if work is not None and (not isinstance(work, dict) or
                                 not isinstance(work.get("active"), bool)):
            raise ValueError
        if any(not isinstance(item, dict) or type(item.get("id")) is not int for item in tasks):
            raise ValueError

        occurrences = Counter()
        converted_extras = []
        for item in extras:
            content = [item[key] for key in ("data", "extra", "saida")]
            if not all(isinstance(value, str) for value in content):
                raise ValueError
            date, duration, end = content
            fingerprint = _digest(content)
            occurrences[fingerprint] += 1
            converted_extras.append({
                "key": f"{fingerprint}:{occurrences[fingerprint]}",
                "date": date, "duration": duration, "end": end,
            })
    except (ValueError, TypeError, KeyError) as error:
        raise ValueError("O backup contém dados inválidos.") from error
    return {"fingerprint": _digest(data), "tasks": tasks, "extras": converted_extras, "work": work}
