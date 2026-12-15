# Workout file format, schema 1

One JSON file per workout, read by `Workouts.kt`. Put it on the device with `./dev workout file.json`.

    {
      "schema": 1,
      "id": "threshold-3x10",
      "name": "Threshold 3x10",
      "planned_date": "2030-01-01",
      "duration_s": 3300,
      "tss": 60,
      "zone": "Threshold",
      "steps": [
        { "type": "warmup",   "s": 600, "from": 0.45, "to": 0.75 },
        { "type": "work",     "s": 600, "lo": 0.95, "hi": 1.00, "name": "Threshold" },
        { "type": "recovery", "s": 180, "lo": 0.50, "hi": 0.50 },
        { "type": "work",     "s": 600, "lo": 0.95, "hi": 1.00, "name": "Threshold" },
        { "type": "recovery", "s": 180, "lo": 0.50, "hi": 0.50 },
        { "type": "work",     "s": 600, "lo": 0.95, "hi": 1.00, "name": "Threshold" },
        { "type": "cooldown", "s": 540, "from": 0.60, "to": 0.40 }
      ]
    }

| Field | Needed | Meaning |
| --- | --- | --- |
| `schema` | yes | 1; a file with another number is ignored |
| `id` | yes | any string, unique |
| `steps` | yes, or one of the next two | the steps, 1 to 400 |
| `steps_outside`, `steps_inside` | no | variants; the road takes `steps_outside`, a trainer `steps_inside`, and each stands in for the other |
| `name` | no | up to 60 characters shown |
| `planned_date` | no | `YYYY-MM-DD`; the workout of the day is listed first |
| `duration_s` | no | seconds; without it the sum of the steps |
| `tss`, `zone` | no | shown only |

A step:

| Field | Meaning |
| --- | --- |
| `type` | `warmup`, `work`, `recovery`, `cooldown`, `steady`; anything else counts as `steady` |
| `s` | whole seconds, at least 1 |
| `lo`, `hi` | target range as a fraction of FTP, 0 to 2.5, `lo` not above `hi` |
| `from`, `to` | instead of `lo` and `hi`: a ramp |
| `name` | optional, up to 24 characters |

- The FTP is the one set on the device; the file holds no watts.
- `lo` = `hi` = 0: no target, ride as you like.
- A target narrower than 6 % of FTP is widened to that around its middle.
- One bad step makes its whole list unusable. Nothing is corrected silently. The other lists are judged by themselves.
