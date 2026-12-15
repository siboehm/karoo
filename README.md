# New Software for the Hammerhead Karoo 3

<a href="demo.mp4"><img src="demo.png" width="300" alt="The data page on a Karoo 3: power in the colour of its zone, heart rate, climbing, ride time, distance, gear, cadence and speed"></a>

[Watch the 30-second demo video](demo.mp4)

This is an Android app that replaces the software on a Karoo 3. I wrote it with Claude over a few weeks. I'm providing it as a starting point for others.

This modified Karoo software has been my main bike computer for about a month and 30 hours of riding now. I prefer it over my previous Garmin 540 because it's less buggy, has better battery life, and has some features that I always wanted to see, like:
* Strava route sync (and deletion) works reliably
* Color-coded heart rate zones
* Automatic bike detection: based on the power meter and gearshift IDs, the app knows whether I'm riding my MTB or my road bike
* Varia beeps that are loud on country roads (where there are rarely cars) and quiet in the city (where there are always cars)
* etc.

How to install: Plug your Karoo into your computer, point Claude at this repo, and have your bikes and sensors nearby. There's no settings screen; Claude will modify the software for your specific setup.

Everything that my Garmin could do, this new software can do too:
* Maps
* Wireless shifting: upcoming chainring shift, gear indicators, battery, hood buttons, etc.
* Power meters
* Varia radar with car alerts
* Indoor trainer control
* Strava syncs without an app

If you're using new sensors that are very different from the ones I added, I'd expect Claude to get the basic functionality working instantly, but it might take 1-2 rides to get everything set up perfectly. Example: my Favero Assioma PRO pedals crash about once an hour if you connect to them over Bluetooth, and take about a minute to restart. I noticed this during the first ride, told Claude about it, and now the Karoo connects via ANT+ instead (note that this is a bug in the power meter pedals, not in my software).
