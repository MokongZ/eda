"""Small executable oracles for P0.1. No database or production transport."""
from dataclasses import dataclass
import json


def canonical(value):
    return json.dumps(value, ensure_ascii=False, allow_nan=False, sort_keys=True, separators=(",", ":"))


def identity(*parts):
    if not all(isinstance(v, str) and v.strip() for v in parts):
        raise ValueError("invalid identity")
    return parts


@dataclass(frozen=True)
class Source:
    project: str
    instance: str
    scope: str
    stream: str

    def prefix(self):
        return identity(self.project, self.instance, self.scope, self.stream)

    def key(self, row, container="default"):
        if row.get("project") != self.project:
            raise ValueError("project mismatch")
        return identity(*self.prefix(), container, row.get("id"))


class EventLog:
    def __init__(self):
        self.receipts = {}
        self.latest = {}

    def accept(self, source, event, container="default"):
        task = event["task"]
        key = source.key(task, container)
        eid = identity(*source.prefix(), event.get("eventId"))
        version = event.get("revision")
        if type(version) is not int or version < 1:
            return "review"
        body = canonical([container, event])
        if eid in self.receipts:
            return "duplicate" if self.receipts[eid] == body else "conflict"
        old = self.latest.get(key)
        value = canonical(task)
        if old and version == old[0] and value != old[1]:
            return "conflict"
        self.receipts[eid] = body
        if old and version <= old[0]:
            return "stale" if version < old[0] else "duplicate"
        self.latest[key] = (version, value)
        return "apply"


class ReviewRequired(ValueError):
    pass


def deletions(previous, current, mode, complete=False, valid=False, explicit=(), *,
              max_ratio=0.5, confirmed=False):
    previous, current, explicit = set(previous), set(current), set(explicit)
    if mode not in {"FULL", "DELTA", "EVENT"} or current & explicit or (mode == "FULL" and explicit):
        raise ValueError("invalid batch")
    if valid is not True:
        return set()
    if mode != "FULL":
        return explicit
    if complete is not True:
        return set()
    if type(max_ratio) not in (float, int) or not 0 <= max_ratio <= 1:
        raise ValueError("invalid deletion limit")
    removed = previous - current
    if confirmed is not True and (not current or len(removed) > max_ratio * len(previous)):
        raise ReviewRequired("empty or excessive deletion")
    return removed


class Window:
    """An incomplete window never replaces the last committed input."""
    def __init__(self):
        self.visible = ()
        self.pending = None

    def begin(self, version, count):
        if type(count) is not int or count <= 0:
            raise ReviewRequired("invalid count")
        self.version, self.count = identity(version)[0], count
        self.pending, self.page = [], 1

    def add(self, number, data):
        if (self.pending is None or number != self.page or data["version"] != self.version
                or data["next"] not in (None, number + 1) or not data["items"]):
            raise ValueError("invalid page")
        rows = self.pending + data["items"]
        if data["next"] is not None:
            if len(rows) >= self.count:
                raise ValueError("unexpected continuation")
            self.pending, self.page = rows, number + 1
            return
        if len(rows) != self.count:
            raise ValueError("incomplete")
        self.visible = tuple(json.loads(canonical(rows)))
        self.pending = None


def candidates(rows, task):
    ref = (task.get("reqRef") or "").strip()
    return sorted(f"{r['project']}/{r['id']}" for r in rows
                  if ref and r["project"] == task["project"] and r["code"] == ref)


class Versions:
    def __init__(self):
        self.bodies = {}
        self.runs = []

    def publish(self, name, body):
        encoded = canonical(body)
        if name in self.bodies and self.bodies[name] != encoded:
            raise ValueError("immutable definition")
        self.bodies[name] = encoded
        self.active = name

    def start(self, name=None):
        version = self.active if name is None else name
        self.runs.append((version, self.bodies[version]))
        return len(self.runs) - 1

    def resolve(self, run):
        return json.loads(self.runs[run][1])


class Links:
    """One task's independent evidence and manual decisions."""
    def __init__(self):
        self.by_rule = {}
        self.excluded = set()
        self.locked = None
        self.revision = 0

    def decide(self, target, lock):
        if lock:
            if target in self.excluded:
                raise ValueError("revoke exclusion first")
            self.locked = target
        else:
            if target == self.locked:
                raise ValueError("revoke lock first")
            self.excluded.add(target)
        self.revision += 1

    def replace(self, rule, matches, expected):
        if expected != self.revision:
            raise ValueError("stale evaluation")
        self.by_rule[rule] = set(matches)
        self.revision += 1

    def effective(self, live):
        if self.locked:
            return {self.locked} & live
        choices = (set().union(*self.by_rule.values()) - self.excluded) & live
        return choices if len(choices) == 1 else set()


class Lease:
    def __init__(self):
        self.token = 0
        self.expiry = 0
        self.done = False

    def claim(self, now, ttl):
        if self.done or ttl <= 0 or now < self.expiry:
            raise ValueError("unavailable")
        self.token += 1
        self.expiry = now + ttl
        return self.token

    def commit(self, token, now):
        if self.done or not self.token or token != self.token or now >= self.expiry:
            raise ValueError("lost lease")
        self.done = True


class Receiver:
    def __init__(self):
        self.applied = {}

    def deliver(self, subscription, change_id, data, lose_ack=False):
        key = identity(subscription, change_id)
        value = canonical(data)
        if self.applied.setdefault(key, value) != value:
            raise ValueError("conflicting retry")
        if lose_ack:
            raise TimeoutError("ack lost after commit")
        return key


def reclaimable(expired, baselines):
    return set(expired).difference(*baselines.values())
