package btools.router;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Plans a route and hands it over as plain numbers. Part of Contained, not of BRouter. */
public final class Directions {
  public final double[] lat;
  public final double[] lon;
  /** Seconds from the start to each point. */
  public final float[] time;
  /** The speed limit on the way to each point as BRouter files it, in km/h, or 0 when the map doesn't say. */
  public final int[] limit;
  /** The kind of road on the way to each point: one of the constants below, 0 for an ordinary road. */
  public final int[] road;
  public static final int MOTORWAY = 1;
  public static final int TRUNK = 2;
  public static final int RAMP = 3;
  /** For each turn: the index of its point, BRouter's turn command and the roundabout exit. */
  public final int[][] turns;

  private Directions(OsmTrack track) {
    int n = track.nodes.size();
    lat = new double[n];
    lon = new double[n];
    time = new float[n];
    limit = new int[n];
    road = new int[n];
    for (int i = 0; i < n; i++) {
      OsmPathElement e = track.nodes.get(i);
      lat[i] = e.getILat() / 1e6 - 90;
      lon[i] = e.getILon() / 1e6 - 180;
      time[i] = e.getTime() - track.nodes.get(0).getTime();
      String tags = e.message == null || e.message.wayKeyValues == null ? "" : e.message.wayKeyValues + " ";
      limit[i] = limit(tags);
      road[i] = tags.contains("highway=motorway ") ? MOTORWAY : tags.contains("highway=trunk ") ? TRUNK
        : tags.contains("highway=motorway_link ") || tags.contains("highway=trunk_link ") ? RAMP : 0;
    }
    List<int[]> found = new ArrayList<>();
    if (track.voiceHints != null) {
      for (VoiceHint h : track.voiceHints.list) {
        if (h.cmd != VoiceHint.END) found.add(new int[]{h.indexInTrack, h.cmd, Math.abs(h.getExitNumber())});
      }
    }
    turns = found.toArray(new int[0][]);
  }

  private static int limit(String tags) {
    boolean back = tags.contains("reversedirection=yes");
    int any = 0;
    for (String tag : tags.split(" ")) {
      int is = tag.indexOf('=');
      if (is < 0) continue;
      String key = tag.substring(0, is);
      if (!key.startsWith("maxspeed")) continue;
      int value;
      try {
        value = Integer.parseInt(tag.substring(is + 1));
      } catch (NumberFormatException e) {
        continue;
      }
      if (key.equals(back ? "maxspeed:backward" : "maxspeed:forward")) return value;
      if (key.equals("maxspeed")) any = value;
    }
    return any;
  }

  /** One search. Another thread can stop it. */
  public static final class Search {
    private final RoutingEngine engine;

    /** Points are latitude, longitude pairs. A heading of -1 means either way is fine. */
    public Search(File segments, File profile, double[] points, int heading, int megabytes) {
      RoutingContext context = new RoutingContext();
      context.localFunction = profile.getPath();
      context.memoryclass = megabytes;
      if (heading >= 0) {
        context.startDirection = heading;
        context.forceUseStartDirection = true;
      }
      List<OsmNodeNamed> stops = new ArrayList<>();
      for (int i = 0; i < points.length; i += 2) {
        OsmNodeNamed stop = new OsmNodeNamed();
        stop.name = i == 0 ? "from" : i == points.length - 2 ? "to" : "via" + i / 2;
        stop.ilat = (int) Math.round((points[i] + 90) * 1e6);
        stop.ilon = (int) Math.round((points[i + 1] + 180) * 1e6);
        stops.add(stop);
      }
      engine = new RoutingEngine(null, null, segments, stops, context);
      engine.quite = true;
    }

    /** Throws an IllegalStateException with BRouter's reason when there is no route. */
    public Directions run(long longestMs) {
      engine.doRun(longestMs);
      if (engine.getErrorMessage() != null) throw new IllegalStateException(engine.getErrorMessage());
      OsmTrack track = engine.getFoundTrack();
      if (track == null || track.nodes.size() < 2) throw new IllegalStateException("no track found");
      return new Directions(track);
    }

    public void stop() {
      engine.terminate();
    }
  }
}
