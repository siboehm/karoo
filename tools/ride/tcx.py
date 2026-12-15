"""A ride as a Garmin TCX file, which Strava and most other sites read. Numbers only: no name and no notes."""
import datetime

TCX = "http://www.garmin.com/xmlschemas/TrainingCenterDatabase/v2"
EXT = "http://www.garmin.com/xmlschemas/ActivityExtension/v2"


def iso(ms):
    at = datetime.datetime.fromtimestamp(ms // 1000, datetime.timezone.utc)
    return at.strftime("%Y-%m-%dT%H:%M:%S.") + "%03dZ" % (ms % 1000)


def build(ride):
    """The TCX text of a ridelog.Ride: one lap, one track point a second."""
    samples, totals = ride.samples(), ride.totals()
    x = ['<?xml version="1.0" encoding="UTF-8"?>',
         '<TrainingCenterDatabase xmlns="%s" xmlns:ns3="%s">' % (TCX, EXT),
         ' <Activities>', '  <Activity Sport="Biking">', '   <Id>%s</Id>' % iso(ride.start_ms),
         '   <Lap StartTime="%s">' % iso(ride.start_ms),
         '    <TotalTimeSeconds>%d</TotalTimeSeconds>' % totals["duration_s"],
         '    <DistanceMeters>%.1f</DistanceMeters>' % totals["distance_m"],
         '    <MaximumSpeed>%.2f</MaximumSpeed>' % totals["max_speed_ms"],
         '    <Calories>0</Calories>']
    if totals["avg_hr"]:
        x.append('    <AverageHeartRateBpm><Value>%d</Value></AverageHeartRateBpm>' % round(totals["avg_hr"]))
        x.append('    <MaximumHeartRateBpm><Value>%d</Value></MaximumHeartRateBpm>' % totals["max_hr"])
    x += ['    <Intensity>Active</Intensity>', '    <TriggerMethod>Manual</TriggerMethod>', '    <Track>']
    for s in samples:
        p = '<Time>%s</Time>' % iso(s.t)
        if s.lat is not None:
            p += ('<Position><LatitudeDegrees>%.6f</LatitudeDegrees><LongitudeDegrees>%.6f</LongitudeDegrees></Position>'
                  % (s.lat, s.lon))
        if s.alt is not None:
            p += '<AltitudeMeters>%.1f</AltitudeMeters>' % s.alt
        p += '<DistanceMeters>%.1f</DistanceMeters>' % s.dist
        if s.hr:
            p += '<HeartRateBpm><Value>%d</Value></HeartRateBpm>' % s.hr
        if s.cadence is not None:
            p += '<Cadence>%d</Cadence>' % s.cadence
        watts = '<ns3:Watts>%d</ns3:Watts>' % s.power if s.power is not None else ''
        p += '<Extensions><ns3:TPX><ns3:Speed>%.2f</ns3:Speed>%s</ns3:TPX></Extensions>' % (s.speed, watts)
        x.append('     <Trackpoint>%s</Trackpoint>' % p)
    x += ['    </Track>', '   </Lap>', '  </Activity>', ' </Activities>', '</TrainingCenterDatabase>', '']
    return '\n'.join(x)
