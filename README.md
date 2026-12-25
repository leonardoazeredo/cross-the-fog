# Defog

A small, browser-based tool that reads your **[Fog of World](https://fogofworld.app/)**
sync data and renders where you've been as an overlay on a real map to help you plan routes that maximise new defogging.

Your Fog of World data is read and rendered entirely in your browser, it is never
uploaded anywhere.

**→ Open the app: <https://szalapak.github.io/defog/>**

## Features

- Parses the Fog of World `Sync/` format (zlib-compressed tiles → visited cells).
- Renders the fog as a canvas overlay on a real basemap (OSM / CyclOSM), decoding only the
  tiles in view so large datasets stay responsive.
- **Fog look:** shade the ground you've visited (colour, opacity, and **Widen** to fatten
  thin tracks).
- **Live "% defogged"** of the current view in the header.
- **Route planning** on foot, snapped to real streets by a router that runs in your browser:
  draggable & line-insertable waypoints, a **Reverse** button that
  re-routes the trip the other way round, distance, walking time + elevation profile,
  and an estimate of the **new area a route would defog**. Export the route as GPX.
  km/mi units.
- **Suggested routes ("surprise me"):** Pick **A → B** and get up
  to three options, routed on the street map in your browser, that maximise defogging within a length budget (fastest
  route + 5/15/30%, your pick), or pick a **start + distance** and get loops that head
  into your foggiest directions. Every option is scored against your actual fog: the cards
  show distance, defogged area and % new ground (no climb on the cards). Tap **Use** to load
  one into the editor for tweaking and export, where its climb and elevation profile appear
  once the heights arrive; editing a pin then re-routes on the street map.

## Privacy

Your Fog of World data is parsed and drawn in your browser and is never sent
to any server. Some features do make outbound requests, and only with the coordinates needed
for that feature (not your fog data). No routing service is involved: **drawing a route by hand**
(and editing a pin of a suggested route or reversing it) and **route
suggestions** are routed entirely on your device and send nothing but the bounding box of the
**street map around your pins** (a kilometre beyond them; a hand-drawn route also asks for its
heights, see **Route elevation** below). Both get the street map from a public Overpass API server
(OpenStreetMap): NextGIS's instance (overpass.nextgis.com; see its
[terms](https://nextgis.com/terms/) and [privacy policy](https://nextgis.com/privacy/)) first, then
the main instance [overpass-api.de](https://overpass-api.de) if NextGIS fails, has not started
answering within 90 seconds or has not finished within 120 seconds; the order is a setting. NextGIS
asks for an access key, sent in each request's address: the phone app carries a key of its own,
which anyone who has the app can read out of it, and the page in a plain browser has none and asks
only the main instance. NextGIS sees the phone's network address and the boxes asked for, as the main
instance does. The street map comes in tiles of 0.025° (about 3 km tall, 2 km wide at mid
latitudes), one 2×2 block at most per request, nearest block first, up to four requests at once
from NextGIS and two from the main instance, each tile saved in the street cache (below) as it
arrives. When a server answers that it is busy, the app sends nothing new and asks again after 15,
30 and then 60 seconds, or at the server's own retry time when that is later; busy answers that come
together count once, and the app gives up when the server is still busy after the third wait with
no answer between. As the main instance's usage policy asks, the phone app's web view identifies the
app to the server by its User-Agent and Referer. That server also caps each app's and each network
address's daily use, and answers 406 once the share is used up: the app then leaves that server
alone for an hour, longer if the server says so. They only see bounding boxes, the same class of
information the basemap tile servers already get, and the streets are compared against your fog
entirely on your device. The street map it fetches is kept as a street cache in your browser's
storage (IndexedDB, as plain data, never uploaded and left out of backups), so planning in an area
you have planned in before needs no connection. After 90 days a copy is out of date: a suggestion in
that area fetches it fresh, using the old copy only while there is no connection. **Route
elevation** (ascent, descent, the profile) comes from the [AWS Open Data terrain
tiles](https://registry.opendata.aws/terrain-tiles/), public elevation data such as SRTM, fetched
from the bucket's own host (`elevation-tiles-prod.s3.amazonaws.com`) one zoom-12 map tile at a time
(about 50 KB each); the server sees only the tile numbers and your connection's address, the same
class of information the basemap tile servers get, and the heights are read on your device. Those
tiles are kept in your browser's storage too (IndexedDB, plain data, never uploaded, left out of
backups). As with any web map, basemap tiles are fetched from their providers (OpenStreetMap /
CyclOSM), which reveals the map area you're viewing to them. In the phone app, **Back up…** writes
one file to a place you choose and makes no network call. The backup holds your activities (every
track with its times), your routes, the Fog of World import you last loaded and the page's saved
settings, and nothing from the caches (street map, elevation tiles, derived fog). It is encrypted
with a passphrase you type into the app, never into the page (SQLCipher), unless you tick "No
encryption" after a warning: an unencrypted backup shows where you were and when. If you lose the
passphrase nobody can open that backup, and if you lose the phone without a backup your history is
gone. **Restore…** replaces your history, routes and settings with the backup's, and your saved fog
if the backup has one, after you confirm. Exports are plain files and happen only when you tap them,
each after a warning you can cancel (Cancel sends nothing). **Export for Fog of World** (phone app)
writes the cells you have explored, imported and from activities, in Fog of World's own format,
which has no encryption and no times; the phone app zips the tiles under `Sync/` and asks where to
save the zip. **GPX** writes the route you planned, point by point. The phone app uses the camera
only on the screen that pairs your watch. The picture is read on the phone and is never saved or
sent. When you scan a pairing QR, the phone connects straight to the address in that QR, which is
your watch's. Nothing passes through a server. The crash log and the page's log lines carry no
positions: a crash-log line is a timestamp and the error's class, never its message. The site also
counts visits with [GoatCounter](https://www.goatcounter.com/), a privacy-friendly, cookie-less
counter (page views only; no personal data, no tracking across sites).

A paired watch may turn on its Wi-Fi right after pairing, after you save a walk, and when you open
the watch app or wake it, also when nothing is waiting. It joins only a Wi-Fi it already knows,
which can be one away from home, and looks there for your phone. Other devices on that Wi-Fi can
see that it looks for this app. On Android 10 to 12 the watch looks on every other network it is on
at that time too. If it does not find the phone, it stops after about three minutes, or as soon as
you leave the watch app. Walks, with their places and times, and routes go encrypted and straight
between the watch and the phone. None of this goes through a server.

While the watch's pairing screen is open, the watch listens on your Wi-Fi for your phone, at most
five minutes per code. Nothing goes through a server.

## Use it

Open **<https://szalapak.github.io/defog/>** in your browser and click
**"Pick your Sync folder…"** to load any Fog of World `Sync` folder. 

## Project layout

```
app/
  index.html        UI (map + sidebar: fog look / plan tabs)
  src/parser.ts     Fog of World format → visited cells (+ tile↔lat/lng math)
  src/fogLayer.js   Leaflet GridLayer that paints the fog, with the look/blend/widen options
  src/route.js      draw-your-own route tool (GPX export)
  src/routeLocal.ts routes the tool's pins on the street map, with heights and estimates
  src/suggest.ts    the suggestion tool: pins, cards, drawing the routes on the map
  src/suggestRun.ts the suggestion engine: candidate generation, defog scoring, loop shaping
  src/unzip.ts      minimal ZIP reader so a Fog of World backup .zip loads directly
  src/main.js       wiring: data loading, style controls, route/suggest UI, persistence
  vendor/           Leaflet + pako 2.1.0 (zlib, one build: pako.min.js), vendored so there's nothing to install
Sync/               
```

## Data format (credits)

The sync format was reverse-engineered by
[CaviarChen/Fog-of-World-Data-Parser](https://github.com/CaviarChen/Fog-of-World-Data-Parser)
(see also [Fog Machine](https://github.com/CaviarChen/fog-machine)). `parser.ts` is a
faithful browser port of that work. World = 512×512 Web-Mercator tiles; each tile file is
zlib-compressed and holds a 128×128 block header indexing 64×64-bit bitmaps. One set bit =
one defogged cell; the grid is 2²² cells wide, which lines up 1:1 with map pixels at zoom 14.

## License

App code: MIT. Vendored libraries keep their own licenses (Leaflet: BSD-2, pako: MIT).
