package com.wesbos.homehq;

import android.content.Context;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Read-only Tado rooms, York weather, and the shared calendar cache.
 * Token and calendar files live in the app files directory, not in the APK.
 * Nothing here changes a setpoint or a calendar event.
 */
final class HubData {
  private static final String CLIENT_ID = "1bb50063-6b0c-4d11-bd99-387f4a91cc46";
  private static final String TOKEN_URL = "https://login.tado.com/oauth2/token";
  private static final String API = "https://my.tado.com/api/v2";
  private static final String YORK_URL = "https://api.open-meteo.com/v1/forecast";
  private static final double YORK_LAT = 53.95763;
  private static final double YORK_LON = -1.08271;
  private static final long TADO_CACHE_MS = 180_000L;
  private static final long WEATHER_CACHE_MS = 30L * 60L * 1000L;
  private static final int TIMEOUT_MS = 20_000;

  private final Context context;
  private final File tokenFile;
  private final File calendarFile;
  private final Object tadoLock = new Object();
  private final Object weatherLock = new Object();
  private JSONObject token;
  private long tokenMtime = -1;
  private boolean refreshBlocked;
  private String tadoCache;
  private long tadoUntil;
  private String weatherCache;
  private long weatherUntil;
  private SSLContext ssl;

  HubData(Context context) {
    this.context = context.getApplicationContext();
    File dir = context.getFilesDir();
    tokenFile = new File(dir, "token.json");
    calendarFile = new File(dir, "calendar.json");
  }

  String tado() {
    synchronized (tadoLock) {
      JSONObject tok = loadToken();
      if (tok == null) return "{\"ok\":false,\"reason\":\"login\",\"rooms\":[]}";
      long now = System.currentTimeMillis();
      if (tadoCache != null && now < tadoUntil) return tadoCache;
      try {
        String payload = fetchTado(tok);
        tadoCache = payload;
        tadoUntil = now + TADO_CACHE_MS;
        return payload;
      } catch (LoginRequired e) {
        return "{\"ok\":false,\"reason\":\"login\",\"rooms\":[]}";
      } catch (ApiProblem e) {
        Log.w(MainActivity.TAG, "tado " + e.kind);
        if (tadoCache != null) return stale(tadoCache);
        return "{\"ok\":false,\"reason\":\"error\",\"rooms\":[]}";
      }
    }
  }

  String weather() {
    synchronized (weatherLock) {
      long now = System.currentTimeMillis();
      if (weatherCache != null && now < weatherUntil) return weatherCache;
      try {
        String payload = fetchWeather();
        weatherCache = payload;
        weatherUntil = now + WEATHER_CACHE_MS;
        return payload;
      } catch (ApiProblem e) {
        Log.w(MainActivity.TAG, "weather " + e.kind);
        if (weatherCache != null) return stale(weatherCache);
        return "{\"ok\":false,\"reason\":\"error\",\"place\":\"York\",\"hours\":[]}";
      }
    }
  }

  String calendar() {
    try {
      String raw = readFile(calendarFile);
      if (raw == null) return "{\"ok\":false,\"updated\":null,\"events\":[]}";
      JSONObject data = new JSONObject(raw);
      JSONArray src = data.optJSONArray("events");
      JSONArray events = new JSONArray();
      if (src != null) {
        for (int i = 0; i < src.length(); i++) {
          JSONObject item = src.optJSONObject(i);
          if (item == null) continue;
          String id = item.optString("id", "");
          if (id.isEmpty() || !safeId(id)) continue;
          String title = item.optString("title", "").trim();
          if (title.isEmpty() || title.indexOf('@') >= 0) continue;
          String start = item.optString("start", "");
          String end = item.optString("end", "");
          if (start.length() < 16 || end.length() < 16 || start.indexOf('T') < 0 || end.indexOf('T') < 0) continue;
          String loc = item.optString("loc", "").trim();
          if (loc.toLowerCase(Locale.ROOT).startsWith("http") || loc.indexOf('@') >= 0) loc = "";
          JSONObject event = new JSONObject();
          event.put("id", clip(id, 120));
          event.put("title", clip(title, 180));
          event.put("start", start.substring(0, 16));
          event.put("end", end.substring(0, 16));
          event.put("allDay", item.optBoolean("allDay", false));
          event.put("loc", clip(loc, 120));
          event.put("cal", clip(item.optString("cal", ""), 24));
          events.put(event);
        }
      }
      JSONObject out = new JSONObject();
      out.put("ok", data.optBoolean("ok", false));
      if (data.isNull("updated")) out.put("updated", JSONObject.NULL);
      else out.put("updated", data.opt("updated"));
      out.put("events", events);
      return out.toString();
    } catch (JSONException e) {
      return "{\"ok\":false,\"updated\":null,\"events\":[]}";
    }
  }

  private JSONObject loadToken() {
    if (!tokenFile.isFile()) {
      token = null;
      tokenMtime = -1;
      return null;
    }
    long mtime = tokenFile.lastModified();
    if (mtime != tokenMtime) {
      try {
        String raw = readFile(tokenFile);
        token = raw == null ? null : new JSONObject(raw);
      } catch (JSONException e) {
        token = null;
      }
      tokenMtime = mtime;
      refreshBlocked = false;
    }
    if (token == null || token.optString("access_token", "").isEmpty()
        || token.optString("refresh_token", "").isEmpty()) return null;
    if (refreshBlocked) return null;
    return token;
  }

  private String fetchTado(JSONObject tok) throws ApiProblem, LoginRequired {
    String access = accessToken(tok);
    JSONObject me;
    try {
      me = getJson(API + "/me", access);
    } catch (LoginRequired e) {
      access = refresh(token);
      me = getJson(API + "/me", access);
    }
    JSONArray homes = me.optJSONArray("homes");
    if (homes == null || homes.length() == 0 || homes.optJSONObject(0) == null) {
      return "{\"ok\":true,\"home\":\"\",\"updated\":" + (System.currentTimeMillis() / 1000L) + ",\"rooms\":[]}";
    }
    JSONObject home = homes.optJSONObject(0);
    String homeId = String.valueOf(home.opt("id"));
    String name = clip(home.optString("name", "").replaceAll("\\s+", " ").trim(), 80);
    Object zonesBody = getAny(API + "/homes/" + homeId + "/zones", access);
    JSONArray zones;
    if (zonesBody instanceof JSONArray) zones = (JSONArray) zonesBody;
    else if (zonesBody instanceof JSONObject) zones = ((JSONObject) zonesBody).optJSONArray("zones");
    else zones = null;
    if (zones == null) zones = new JSONArray();
    JSONArray rooms = new JSONArray();
    for (int i = 0; i < zones.length(); i++) {
      JSONObject zone = zones.optJSONObject(i);
      if (zone == null || zone.isNull("id")) continue;
      String stateUrl = API + "/homes/" + homeId + "/zones/" + zone.opt("id") + "/state";
      JSONObject state;
      try {
        state = getJson(stateUrl, access);
      } catch (LoginRequired e) {
        access = refresh(token);
        state = getJson(stateUrl, access);
      }
      JSONObject room = roomFrom(zone, state);
      if (room != null) rooms.put(room);
    }
    Log.i(MainActivity.TAG, "tado rooms " + rooms.length());
    JSONObject out = new JSONObject();
    try {
      out.put("ok", true);
      out.put("home", name);
      out.put("updated", System.currentTimeMillis() / 1000L);
      out.put("rooms", rooms);
    } catch (JSONException e) {
      throw new ApiProblem("json");
    }
    return out.toString();
  }

  private String accessToken(JSONObject tok) throws ApiProblem, LoginRequired {
    long expires = (long) tok.optDouble("expires_at", 0);
    if (System.currentTimeMillis() / 1000L < expires - 30) return tok.optString("access_token");
    return refresh(tok);
  }

  private String refresh(JSONObject tok) throws ApiProblem, LoginRequired {
    String url = TOKEN_URL
        + "?client_id=" + enc(CLIENT_ID)
        + "&grant_type=refresh_token"
        + "&refresh_token=" + enc(tok.optString("refresh_token", ""));
    HttpResult res = request(url, true, null);
    JSONObject body;
    try {
      body = new JSONObject(res.body.isEmpty() ? "{}" : res.body);
    } catch (JSONException e) {
      throw new ApiProblem("refresh");
    }
    if (body.optString("access_token", "").isEmpty()) {
      String err = body.optString("error", "");
      if ("invalid_grant".equals(err) || "invalid_token".equals(err) || res.code == 400 || res.code == 401) {
        refreshBlocked = true;
        throw new LoginRequired();
      }
      throw new ApiProblem("refresh");
    }
    saveToken(body, tok);
    token = loadToken();
    if (token == null) throw new ApiProblem("refresh");
    refreshBlocked = false;
    return token.optString("access_token");
  }

  private void saveToken(JSONObject payload, JSONObject previous) throws ApiProblem {
    String refresh = payload.optString("refresh_token", "");
    if (refresh.isEmpty() && previous != null) refresh = previous.optString("refresh_token", "");
    String access = payload.optString("access_token", "");
    if (access.isEmpty() || refresh.isEmpty()) throw new ApiProblem("token");
    int expiresIn = payload.optInt("expires_in", 600);
    if (expiresIn < 60) expiresIn = 60;
    JSONObject data = new JSONObject();
    try {
      data.put("access_token", access);
      data.put("refresh_token", refresh);
      data.put("expires_at", System.currentTimeMillis() / 1000L + expiresIn - 30);
      data.put("token_type", payload.optString("token_type", "Bearer"));
    } catch (JSONException e) {
      throw new ApiProblem("token");
    }
    File tmp = new File(tokenFile.getParentFile(), "token.json.tmp");
    try {
      FileOutputStream out = new FileOutputStream(tmp);
      try {
        out.write(data.toString().getBytes("UTF-8"));
        out.write('\n');
      } finally {
        out.close();
      }
      if (!tmp.renameTo(tokenFile)) throw new IOException("rename");
    } catch (IOException e) {
      throw new ApiProblem("token");
    }
    tokenMtime = -1;
  }

  private JSONObject getJson(String url, String access) throws ApiProblem, LoginRequired {
    Object body = getAny(url, access);
    if (body instanceof JSONObject) return (JSONObject) body;
    throw new ApiProblem("http");
  }

  private Object getAny(String url, String access) throws ApiProblem, LoginRequired {
    HttpResult res = request(url, false, access);
    if (res.code == 401) throw new LoginRequired();
    if (res.code == 429) throw new ApiProblem("rate");
    if (res.code != 200) throw new ApiProblem("http");
    try {
      String text = res.body.isEmpty() ? "{}" : res.body;
      if (text.startsWith("[")) return new JSONArray(text);
      return new JSONObject(text);
    } catch (JSONException e) {
      throw new ApiProblem("http");
    }
  }

  private String fetchWeather() throws ApiProblem {
    String url = YORK_URL
        + "?latitude=" + YORK_LAT
        + "&longitude=" + YORK_LON
        + "&current=" + enc("temperature_2m,apparent_temperature,weather_code,wind_speed_10m")
        + "&hourly=" + enc("temperature_2m,precipitation_probability,weather_code")
        + "&daily=" + enc("temperature_2m_max,temperature_2m_min")
        + "&timezone=" + enc("Europe/London")
        + "&forecast_days=2";
    HttpResult res = request(url, false, null);
    if (res.code != 200) throw new ApiProblem("weather");
    JSONObject body;
    try {
      body = new JSONObject(res.body.isEmpty() ? "{}" : res.body);
    } catch (JSONException e) {
      throw new ApiProblem("weather");
    }
    Calendar london = Calendar.getInstance(TimeZone.getTimeZone("Europe/London"));
    String report = yorkFrom(body, london);
    return report;
  }

  private String yorkFrom(JSONObject payload, Calendar now) throws ApiProblem {
    JSONObject current = payload.optJSONObject("current");
    if (current == null) current = new JSONObject();
    Integer temp = num(current.opt("temperature_2m"));
    if (temp == null) throw new ApiProblem("weather");
    int hour = now.get(Calendar.HOUR_OF_DAY);
    String[] cond = weatherCond(current.opt("weather_code"), hour);
    JSONObject daily = payload.optJSONObject("daily");
    JSONArray highs = daily == null ? null : daily.optJSONArray("temperature_2m_max");
    JSONArray lows = daily == null ? null : daily.optJSONArray("temperature_2m_min");
    JSONObject hourly = payload.optJSONObject("hourly");
    JSONArray times = hourly == null ? null : hourly.optJSONArray("time");
    JSONArray temps = hourly == null ? null : hourly.optJSONArray("temperature_2m");
    JSONArray codes = hourly == null ? null : hourly.optJSONArray("weather_code");
    JSONArray pops = hourly == null ? null : hourly.optJSONArray("precipitation_probability");
    SimpleDateFormat keyFmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:00", Locale.US);
    keyFmt.setTimeZone(TimeZone.getTimeZone("Europe/London"));
    String key = keyFmt.format(now.getTime());
    int start = 0;
    if (times != null) {
      for (int i = 0; i < times.length(); i++) {
        String stamp = times.optString(i, "");
        if (stamp.equals(key)) {
          start = i;
          break;
        }
        if (stamp.compareTo(key) > 0) {
          start = i;
          break;
        }
      }
    }
    JSONArray hours = new JSONArray();
    int[] steps = {0, 2, 4, 6};
    for (int step : steps) {
      int i = start + step;
      if (times == null || temps == null || codes == null) break;
      if (i >= times.length() || i >= temps.length() || i >= codes.length()) continue;
      String stamp = times.optString(i, "");
      int slotHour = hour;
      if (stamp.length() >= 13) {
        try {
          slotHour = Integer.parseInt(stamp.substring(11, 13));
        } catch (NumberFormatException e) {
          slotHour = hour;
        }
      }
      String[] slotCond = weatherCond(codes.opt(i), slotHour);
      Integer pop = pops != null && i < pops.length() ? num(pops.opt(i)) : Integer.valueOf(0);
      JSONObject slot = new JSONObject();
      try {
        slot.put("label", step == 0 ? "Now" : ("+" + step + "h"));
        putNum(slot, "t", num(temps.opt(i)));
        slot.put("c", slotCond[0]);
        slot.put("p", pop == null ? 0 : pop.intValue());
        hours.put(slot);
      } catch (JSONException e) {
        throw new ApiProblem("weather");
      }
    }
    JSONObject out = new JSONObject();
    try {
      out.put("ok", true);
      out.put("place", "York");
      out.put("temp", temp.intValue());
      putNum(out, "feels", num(current.opt("apparent_temperature")));
      putNum(out, "wind", num(current.opt("wind_speed_10m")));
      if (hours.length() > 0) out.put("rain", hours.getJSONObject(0).optInt("p"));
      else out.put("rain", JSONObject.NULL);
      putNum(out, "hi", highs != null && highs.length() > 0 ? num(highs.opt(0)) : null);
      putNum(out, "lo", lows != null && lows.length() > 0 ? num(lows.opt(0)) : null);
      out.put("cond", cond[0]);
      out.put("label", cond[1]);
      out.put("hours", hours);
      out.put("updated", System.currentTimeMillis() / 1000L);
    } catch (JSONException e) {
      throw new ApiProblem("weather");
    }
    Log.i(MainActivity.TAG, "york weather " + cond[1]);
    return out.toString();
  }

  private static JSONObject roomFrom(JSONObject zone, JSONObject state) {
    JSONObject sensors = state.optJSONObject("sensorDataPoints");
    JSONObject inside = sensors == null ? null : sensors.optJSONObject("insideTemperature");
    Double celsius = inside == null ? null : dbl(inside.opt("celsius"));
    if (celsius == null) return null;
    JSONObject setting = state.optJSONObject("setting");
    JSONObject target = setting == null ? null : setting.optJSONObject("temperature");
    Double targetC = target == null ? null : dbl(target.opt("celsius"));
    JSONObject activity = state.optJSONObject("activityDataPoints");
    JSONObject heatObj = activity == null ? null : activity.optJSONObject("heatingPower");
    Double heat = heatObj == null ? null : dbl(heatObj.opt("percentage"));
    JSONObject humidityObj = sensors == null ? null : sensors.optJSONObject("humidity");
    Double humidity = humidityObj == null ? null : dbl(humidityObj.opt("percentage"));
    String name = clip(zone.optString("name", "Room").replaceAll("\\s+", " ").trim(), 80);
    if (name.isEmpty()) name = "Room";
    String power = setting == null ? "OFF" : setting.optString("power", "OFF");
    if (!"ON".equals(power) && !"OFF".equals(power)) power = "OFF";
    JSONObject room = new JSONObject();
    try {
      room.put("name", name);
      room.put("celsius", celsius.doubleValue());
      if (targetC == null) room.put("set", JSONObject.NULL);
      else room.put("set", targetC.doubleValue());
      room.put("power", power);
      room.put("heating", heat == null ? 0 : heat.doubleValue());
      if (humidity == null) room.put("humidity", JSONObject.NULL);
      else room.put("humidity", humidity.doubleValue());
    } catch (JSONException e) {
      return null;
    }
    return room;
  }

  private static String[] weatherCond(Object codeValue, int hour) {
    int code;
    try {
      code = codeValue instanceof Number ? ((Number) codeValue).intValue() : Integer.parseInt(String.valueOf(codeValue));
    } catch (NumberFormatException e) {
      return new String[] {"cloud", "Unknown"};
    }
    String cond;
    String label;
    if (code == 0) {
      cond = "sun";
      label = "Clear";
    } else if (code == 1) {
      cond = "partly";
      label = "Mainly clear";
    } else if (code == 2) {
      cond = "partly";
      label = "Partly cloudy";
    } else if (code == 3) {
      cond = "cloud";
      label = "Overcast";
    } else if (code == 45 || code == 48) {
      cond = "cloud";
      label = "Fog";
    } else if (code == 51 || code == 53 || code == 55 || code == 56 || code == 57) {
      cond = "rain";
      label = "Drizzle";
    } else if (code == 61 || code == 63 || code == 80 || code == 81) {
      cond = "rain";
      label = "Rain";
    } else if (code == 65 || code == 82) {
      cond = "rain";
      label = "Heavy rain";
    } else if (code == 66 || code == 67) {
      cond = "rain";
      label = "Freezing rain";
    } else if (code == 71 || code == 73 || code == 75 || code == 77 || code == 85 || code == 86) {
      cond = "cloud";
      label = "Snow";
    } else if (code == 95 || code == 96 || code == 99) {
      cond = "rain";
      label = "Thunder";
    } else {
      cond = "cloud";
      label = "Cloudy";
    }
    if ("sun".equals(cond) && (hour >= 22 || hour < 6)) return new String[] {"moon", "Clear"};
    return new String[] {cond, label};
  }

  private HttpResult request(String url, boolean post, String bearer) throws ApiProblem {
    HttpURLConnection c = null;
    try {
      c = (HttpURLConnection) new URL(url).openConnection();
      c.setConnectTimeout(TIMEOUT_MS);
      c.setReadTimeout(TIMEOUT_MS);
      c.setUseCaches(false);
      c.setRequestProperty("Accept", "application/json");
      c.setRequestProperty("User-Agent", "homehq-tado/1");
      if (c instanceof HttpsURLConnection) {
        ((HttpsURLConnection) c).setSSLSocketFactory(tls().getSocketFactory());
      }
      if (bearer != null) c.setRequestProperty("Authorization", "Bearer " + bearer);
      if (post) {
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.getOutputStream().close();
      }
      int code = c.getResponseCode();
      InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
      String body = in == null ? "" : readStream(in);
      HttpResult result = new HttpResult();
      result.code = code;
      result.body = body;
      return result;
    } catch (IOException e) {
      String detail = e.getMessage() == null ? "" : e.getMessage().replace('\n', ' ');
      if (detail.length() > 140) detail = detail.substring(0, 140);
      throw new ApiProblem(e.getClass().getSimpleName() + " " + detail);
    } finally {
      if (c != null) c.disconnect();
    }
  }

  private static String readFile(File file) {
    try {
      FileInputStream in = new FileInputStream(file);
      try {
        return readStream(in);
      } finally {
        in.close();
      }
    } catch (IOException e) {
      return null;
    }
  }

  private static String readStream(InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    byte[] chunk = new byte[4096];
    int n;
    while ((n = in.read(chunk)) >= 0) buf.write(chunk, 0, n);
    return buf.toString("UTF-8");
  }

  private static String stale(String cached) {
    try {
      JSONObject copy = new JSONObject(cached);
      copy.put("stale", true);
      return copy.toString();
    } catch (JSONException e) {
      return cached;
    }
  }

  private static void putNum(JSONObject obj, String key, Integer value) throws JSONException {
    if (value == null) obj.put(key, JSONObject.NULL);
    else obj.put(key, value.intValue());
  }

  private static Integer num(Object value) {
    Double n = dbl(value);
    if (n == null) return null;
    return Integer.valueOf((int) Math.round(n.doubleValue()));
  }

  private static Double dbl(Object value) {
    if (!(value instanceof Number) || value instanceof Boolean) return null;
    return Double.valueOf(((Number) value).doubleValue());
  }

  private static boolean safeId(String id) {
    for (int i = 0; i < id.length(); i++) {
      char ch = id.charAt(i);
      boolean ok = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')
          || ch == '_' || ch == '-';
      if (!ok) return false;
    }
    return true;
  }

  private static String clip(String value, int max) {
    if (value == null) return "";
    return value.length() <= max ? value : value.substring(0, max);
  }

  private static String enc(String value) {
    try {
      return URLEncoder.encode(value, "UTF-8");
    } catch (java.io.UnsupportedEncodingException e) {
      return "";
    }
  }

  /** Android 6 does not trust the 2026 Let's Encrypt chain Open-Meteo uses. */
  private SSLContext tls() throws ApiProblem {
    if (ssl != null) return ssl;
    try {
      TrustManagerFactory system = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      system.init((KeyStore) null);
      final X509TrustManager systemTm = trustManager(system);
      KeyStore extra = KeyStore.getInstance(KeyStore.getDefaultType());
      extra.load(null, null);
      extra.setCertificateEntry("isrg-x1", certificate(R.raw.isrg_root_x1));
      extra.setCertificateEntry("isrg-yr", certificate(R.raw.isrg_root_yr));
      TrustManagerFactory more = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      more.init(extra);
      final X509TrustManager extraTm = trustManager(more);
      X509TrustManager both = new X509TrustManager() {
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
          systemTm.checkClientTrusted(chain, authType);
        }
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
          try {
            systemTm.checkServerTrusted(chain, authType);
          } catch (CertificateException e) {
            extraTm.checkServerTrusted(chain, authType);
          }
        }
        public X509Certificate[] getAcceptedIssuers() {
          return systemTm.getAcceptedIssuers();
        }
      };
      SSLContext sc = SSLContext.getInstance("TLSv1.2");
      sc.init(null, new TrustManager[] {both}, null);
      ssl = sc;
      return sc;
    } catch (Exception e) {
      throw new ApiProblem("tls");
    }
  }

  private X509Certificate certificate(int resId) throws Exception {
    InputStream in = context.getResources().openRawResource(resId);
    try {
      return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
    } finally {
      in.close();
    }
  }

  private static X509TrustManager trustManager(TrustManagerFactory factory) throws ApiProblem {
    for (TrustManager manager : factory.getTrustManagers()) {
      if (manager instanceof X509TrustManager) return (X509TrustManager) manager;
    }
    throw new ApiProblem("tls");
  }

  private static final class HttpResult {
    int code;
    String body;
  }

  private static final class ApiProblem extends Exception {
    final String kind;
    ApiProblem(String kind) { this.kind = kind; }
  }

  private static final class LoginRequired extends Exception {}
}
