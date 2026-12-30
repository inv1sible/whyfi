from django.db import migrations, models


class Migration(migrations.Migration):
    """Lucky-shot results parsed from the mission log at upload
    (maintainer 2026-12-30: found Wi-Fi passwords ride along)."""

    dependencies = [
        ("scans", "0025_alter_monitormission_report"),
    ]

    operations = [
        migrations.AddField(
            model_name="monitormission",
            name="lucky_shots",
            field=models.JSONField(blank=True, default=list),
        ),
    ]
