from rest_framework.permissions import BasePermission


class IsSuperUser(BasePermission):
    """Allow only a logged-in Django superuser.

    The per-user scoping layer (see sensors/scoping.py) lets non-admin accounts
    see their own sensors' data. Everything that is *not* per-sensor data —
    system configuration (floor plans, ground truth, calibration), analytical
    tooling (the localization benchmark), destructive bulk operations, building
    and distributing the Android app, and account/assignment management — stays
    admin-only and is gated with this permission. A scoped colleague gets a 403
    rather than a scoped-but-reachable view of global machinery.
    """

    message = "This action is restricted to administrators."

    def has_permission(self, request, view):
        user = getattr(request, "user", None)
        return bool(user and user.is_authenticated and getattr(user, "is_superuser", False))
