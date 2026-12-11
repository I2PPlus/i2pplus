package edu.internet2.ndt;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import org.json.simple.JsonObject;
import org.json.simple.Jsoner;

/* Created by Sebastian Malecki on 13.05.14. */

/**
 * <p>Utility class for JSON object manipulation and message handling.
 */
public class JSONUtils {

    /**
     * <p>Constructor. Each helper parses the JSON text it is handed and returns a
     * value, so an instance carries no state.
     */
    public JSONUtils() {}

    /**
     * <p>
     * Function that return value from json object represented by jsontext containing a single message
     * which is assigned to "msg" key.
     * @param jsonTxt {String} JSON object
     * @return {int} obtained value from JSON object
     */
    public static String getSingleMessage(String jsonTxt) {
        return getValueFromJsonObj(jsonTxt, "msg");
    }

    /**
     * <p>Function that return value for given key from json object represented by jsontext.
     * @param jsonTxt {String} JSON object
     * @param key {int} key by which value should be obtained from JSON map
     * @return {int} obtained value from JSON map
     */
    public static String getValueFromJsonObj(String jsonTxt, String key) {
        Map json = (Map)Jsoner.deserialize(jsonTxt, (JsonObject)null);
        if (json == null)
            return null;
        Iterator iter = json.entrySet().iterator();
        while(iter.hasNext()){
            Map.Entry entry = (Map.Entry)iter.next();
            if (entry.getKey().equals(key)) {return entry.getValue().toString();}
        }
        return null;
    }

    /**
     * <p>Function that add new value to JSON map.
     * @param jsonTxt {String} JSON object
     * @param key {String} key by which value should be assigned to JSON map
     * @param value {String} value for given key
     * @return {String} json object with added value.
     */
    public static String addValueToJsonObj(String jsonTxt, String key, String value) {
        JsonObject json = Jsoner.deserialize(jsonTxt, (JsonObject)null);
        if (json == null)
            json = new JsonObject();
        json.put(key, value);

        return json.toJson();
    }

    /**
     * <p>Function that return json object represented by jsontext and included
     * single message assigned to "msg" key.
     * @param msg {byte[]} message which should be assigned to json object
     * @return {byte[]} json object represented by jsontext and encodes into a sequence of bytes
     */
    public static byte[] createJsonObj(byte[] msg) {
        JsonObject obj = new JsonObject();
        obj.put("msg", new String(msg, StandardCharsets.UTF_8));

        return obj.toJson().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * <p>Function that return json object represented by jsontext and included
     * single message assigned to "msg" key.
     * @param msg {byte[]} message which should be assigned to json object
     * @param tests the test IDs whose results should be included
     * @return {byte[]} json object represented by jsontext and encodes into a sequence of bytes
     * @since 0.9.45
     */
    public static byte[] createJsonLoginObj(byte[] msg, byte tests) {
        JsonObject obj = new JsonObject();
        obj.put("msg", new String(msg, StandardCharsets.UTF_8));
        obj.put("tests", Integer.toString(tests & 0xff));
        return obj.toJson().getBytes(StandardCharsets.UTF_8);
    }
}
