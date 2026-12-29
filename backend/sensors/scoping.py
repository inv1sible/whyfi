"""Per-user sensor scoping — the single source of truth for "which sensors may
this request see".

A superuser sees every sensor (and so every scan session, observation and
device aggregate). A non-superuser Django account sees only the sensors
assigned to it via ``Sensor.users`` (see the model). This is the whole of the
multi-user data boundary: the backend otherwise exposes all data to any
logged-in session (see AGENTS.md "Auth is two independent layers").

Enforcement is centralised so it cannot be forgotten on one endpoint and leak:
every data path in ``scans/views.py`` funnels its sensor restriction through
``effective_sensor_ids`` → ``apply_sensor_filter`` / ``recent_session_ids``,
and ``scoped_sensor_ids`` is the one function that decides the visible set.

Return contract (used by both the filter helper and ``recent_session_ids``):

* ``None``  — no restriction at all (the viewer is a superuser).
* ``[...]`` — restrict to exactly these sensor ids. An **empty** list means
  "this viewer may see nothing", which is a real, enforced restriction (a
  non-superuser with no sensors assigned), *not* "all sensors". Callers must
  therefore test ``is None`` / ``is not None``, never truthiness.
"""


def scoped_sensor_ids(user):
    """The sensor ids ``user`` may see, or ``None`` for unrestricted.

    ``None`` only for a superuser. A non-superuser Django account returns the
    (possibly empty) list of sensor ids assigned to it. Anything without a
    ``sensors`` relation that still reaches here (e.g. a ``Sensor`` instance
    from token auth, which never hits the session-authenticated data
    endpoints) is treated as unrestricted — those endpoints gate it out by
    authentication, not by this list.
    """
    if user is None or not getattr(user, "is_authenticated", False):
        return []
    if getattr(user, "is_superuser", False):
        return None
    related = getattr(user, "sensors", None)
    if related is None:
        return None
    return [str(pk) for pk in related.values_list("id", flat=True)]
