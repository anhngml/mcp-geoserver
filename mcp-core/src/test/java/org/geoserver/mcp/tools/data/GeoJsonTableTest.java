package org.geoserver.mcp.tools.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.geoserver.mcp.tool.ToolException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.MultiLineString;
import org.locationtech.jts.geom.MultiPoint;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.Polygon;

class GeoJsonTableTest {
    static final String POINT = "{\"type\":\"Point\",\"coordinates\":[109.2,12.2]}";
    static final String LINE = "{\"type\":\"LineString\",\"coordinates\":[[109,12],[110,13]]}";
    static final String SQUARE = "[[[1,1],[2,1],[2,2],[1,1]]]";

    @SuppressWarnings("unchecked")
    static Map<String, Object> read(String json) {
        try {
            return new ObjectMapper().readValue(json, Map.class);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    static String feature(String geometry, String properties) {
        return "{\"type\":\"Feature\",\"geometry\":" + geometry + ",\"properties\":" + properties + "}";
    }

    static String collection(String... features) {
        return "{\"type\":\"FeatureCollection\",\"features\":[" + String.join(",", features) + "]}";
    }

    static GeoJsonTable parse(String json) {
        return GeoJsonTable.parse(read(json), 10);
    }

    static GeoJsonTable column(String... values) {
        return parse(collection(Arrays.stream(values).map(v -> feature(POINT, "{\"a\":" + v + "}")).toArray(String[]::new)));
    }

    static Stream<Arguments> columnTypes() {
        return Stream.of(
                Arguments.of(Boolean.class, List.of("true", "null", "false"), Arrays.asList(true, null, false)),
                Arguments.of(Long.class, List.of("1", "-9223372036854775808", "9223372036854775807"), List.of(1L, Long.MIN_VALUE, Long.MAX_VALUE)),
                Arguments.of(Double.class, List.of("1", "9223372036854775808"), List.of(1d, 0x1p63)),
                Arguments.of(Double.class, List.of("1", "2.5"), List.of(1d, 2.5)),
                Arguments.of(Double.class, List.of("1.0"), List.of(1d)),
                Arguments.of(String.class, List.of("null", "null"), Arrays.asList(null, null)),
                Arguments.of(String.class, List.of("true", "1", "12345678.5"), List.of("true", "1", "12345678.5")),
                Arguments.of(String.class, List.of("\"2026-01-02\"", "\"01\""), List.of("2026-01-02", "01")));
    }

    @ParameterizedTest
    @MethodSource
    void columnTypes(Class<?> type, List<String> values, List<Object> stored) {
        GeoJsonTable t = column(values.toArray(String[]::new));
        assertEquals(type, t.columns().get(0).type());
        assertEquals(stored, t.rows().stream().map(r -> r.values().get(0)).collect(Collectors.toCollection(ArrayList::new)));
    }

    @Test
    void missingPropertiesAreNull() {
        GeoJsonTable t = parse(collection(feature(POINT, "{\"a\":1}"), feature(POINT, "null"), feature(POINT, "{\"b\":true}")));
        assertEquals(List.of("a", "b"), t.columns().stream().map(GeoJsonTable.Column::name).toList());
        assertEquals(Arrays.asList(null, null), t.rows().get(1).values());
        assertEquals(Arrays.asList(null, true), t.rows().get(2).values());
    }

    @Test
    void columnNames() {
        Map<String, String> names = GeoJsonTable.columnNames(List.of("Tên", "ten", "fid", "Geom", "xmin", "Đường đi", "Te\u0302n", "", "人口", "km²"));
        assertEquals(List.of("ten", "ten_2", "fid_2", "geom_2", "xmin_2", "duong_di", "ten_3", "_", "__", "km_"), List.copyOf(names.values()));
    }

    @Test
    void longColumnNamesStayDistinctWithin63Characters() {
        String same = "a".repeat(70);
        List<String> names = List.copyOf(GeoJsonTable.columnNames(List.of(same, same + "b", same + "c")).values());
        assertEquals(List.of("a".repeat(63), "a".repeat(61) + "_2", "a".repeat(61) + "_3"), names);
    }

    @Test
    void suffixNeverTakesAnExistingName() {
        assertEquals(List.of("a_2", "a", "a_3"), List.copyOf(GeoJsonTable.columnNames(List.of("a_2", "a", "A")).values()));
    }

    @Test
    void geometryTypeFollowsTheFamily() {
        assertEquals(Point.class, parse(collection(feature(POINT, "{}"))).geometryType());
        assertEquals(LineString.class, parse(collection(feature(LINE, "{}"))).geometryType());
        assertEquals(Polygon.class, parse(collection(feature("{\"type\":\"Polygon\",\"coordinates\":" + SQUARE + "}", "{}"))).geometryType());
        GeoJsonTable points = parse(collection(feature(POINT, "{}"), feature("{\"type\":\"MultiPoint\",\"coordinates\":[[1,2],[3,4]]}", "{}")));
        assertEquals(MultiPoint.class, points.geometryType());
        assertTrue(points.rows().stream().allMatch(r -> r.geometry() instanceof MultiPoint));
        GeoJsonTable lines = parse(collection(feature("{\"type\":\"MultiLineString\",\"coordinates\":[[[1,2],[3,4]]]}", "{}"), feature(LINE, "{}")));
        assertEquals(MultiLineString.class, lines.geometryType());
        assertTrue(lines.rows().stream().allMatch(r -> r.geometry() instanceof MultiLineString));
    }

    @Test
    void heightIsDroppedHolesAreKept() {
        GeoJsonTable t = parse(collection(feature("{\"type\":\"Point\",\"coordinates\":[180,-90,55.5]}", "{}")));
        assertEquals("POINT (180 -90)", t.rows().get(0).geometry().toText());
        assertTrue(Double.isNaN(t.rows().get(0).geometry().getCoordinate().getZ()));
        t = parse(collection(feature("{\"type\":\"Polygon\",\"coordinates\":[[[0,0],[9,0],[9,9],[0,0]],[[5,1],[6,1],[6,2],[5,1]]]}", "{}")));
        assertEquals(1, ((Polygon) t.rows().get(0).geometry()).getNumInteriorRing());
    }

    @ParameterizedTest
    @ValueSource(strings = {"EPSG:4326", "epsg:4326", "urn:ogc:def:crs:EPSG::4326", "urn:ogc:def:crs:OGC:1.3:CRS84", "CRS84",
            "http://www.opengis.net/def/crs/EPSG/0/4326", "http://www.opengis.net/def/crs/OGC/1.3/CRS84"})
    void acceptsLonLatCrs(String name) {
        String crs = "{\"type\":\"name\",\"properties\":{\"name\":\"" + name + "\"}}";
        assertEquals(1, parse(collection(feature(POINT, "{}")).replaceFirst("\\{", "{\"crs\":" + crs + ",")).rows().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"type\":\"name\",\"properties\":{\"name\":\"EPSG:3857\"}}",
            "{\"type\":\"name\",\"properties\":{\"name\":\"EPSG:43260\"}}",
            "{\"type\":\"name\",\"properties\":{\"name\":\"EPSG:14326\"}}",
            "{\"type\":\"link\",\"properties\":{\"href\":\"http://example.com\"}}",
            "\"EPSG:4326\""})
    void refusesOtherCrsOnEveryLevel(String crs) {
        String member = "{\"crs\":" + crs + ",";
        for (String json : List.of(
                collection(feature(POINT, "{}")).replaceFirst("\\{", member),
                collection(feature(POINT, "{}").replaceFirst("\\{", member)),
                collection(feature(POINT.replaceFirst("\\{", member), "{}")))) {
            assertTrue(assertThrows(ToolException.class, () -> parse(json)).getMessage().contains("EPSG:4326"), json);
        }
    }

    @Test
    void nullCrsCountsAsAbsent() {
        assertEquals(1, parse(collection(feature(POINT, "{}")).replaceFirst("\\{", "{\"crs\":null,")).rows().size());
    }

    static Stream<String> badGeometries() {
        return Stream.of("null", "[1,2]", "{\"type\":\"GeometryCollection\",\"geometries\":[]}",
                "{\"type\":\"Point\"}", "{\"type\":\"Point\",\"coordinates\":[]}", "{\"type\":\"Point\",\"coordinates\":[1]}",
                "{\"type\":\"Point\",\"coordinates\":[\"1\",\"2\"]}", "{\"type\":\"Point\",\"coordinates\":[180.1,0]}",
                "{\"type\":\"Point\",\"coordinates\":[-180.1,0]}", "{\"type\":\"Point\",\"coordinates\":[0,90.1]}",
                "{\"type\":\"Point\",\"coordinates\":[0,-90.1]}", "{\"type\":\"Point\",\"coordinates\":[1e999,0]}",
                "{\"type\":\"MultiPoint\",\"coordinates\":[]}", "{\"type\":\"LineString\",\"coordinates\":[[1,1]]}",
                "{\"type\":\"Polygon\",\"coordinates\":[[[1,1],[2,1],[1,1]]]}",
                "{\"type\":\"Polygon\",\"coordinates\":[[[1,1],[2,1],[2,2],[1,2]]]}", "{\"type\":\"Polygon\",\"coordinates\":[[]]}");
    }

    @ParameterizedTest
    @MethodSource("badGeometries")
    void refusesBadGeometry(String geometry) {
        ToolException e = assertThrows(ToolException.class, () -> parse(collection(feature(POINT, "{}"), feature(geometry, "{}"))));
        assertTrue(e.getMessage().startsWith("features[1] "), e.getMessage());
        assertFalse(e.getMessage().contains("180.1"), e.getMessage());
    }

    @Test
    void refusesNotANumber() {
        Map<String, Object> point = Map.of("type", "Point", "coordinates", List.of(Double.NaN, 1));
        Map<String, Object> geojson = Map.of("type", "FeatureCollection", "features", List.of(Map.of("type", "Feature", "geometry", point)));
        assertThrows(ToolException.class, () -> GeoJsonTable.parse(geojson, 10));
    }

    @Test
    void refusesMixedFamiliesAndBadStructure() {
        for (String json : List.of(collection(feature(POINT, "{}"), feature(LINE, "{}")), "{\"type\":\"Feature\"}", "{\"type\":\"FeatureCollection\"}",
                collection(POINT), collection("null"), collection(feature(POINT, "[1]")))) {
            assertThrows(ToolException.class, () -> parse(json), json);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"secret\":1}", "[\"secret\"]", "1e999"})
    void refusesValuesThatDoNotFitAColumn(String value) {
        ToolException e = assertThrows(ToolException.class, () -> parse(collection(feature(POINT, "{\"Tên\\nxã\":" + value + "}"))));
        assertTrue(e.getMessage().contains("'ten_xa'"), e.getMessage());
        assertFalse(e.getMessage().contains("secret") || e.getMessage().contains("\n"), e.getMessage());
    }

    @Test
    void columnLimit() {
        assertEquals(50, parse(collection(feature(POINT, wide(50)))).columns().size());
        assertThrows(ToolException.class, () -> parse(collection(feature(POINT, wide(51)))));
    }

    static String wide(int n) {
        return IntStream.range(0, n).mapToObj(i -> "\"c" + i + "\":" + i).collect(Collectors.joining(",", "{", "}"));
    }

    @Test
    void nullConvertsToNull() {
        assertNull(GeoJsonTable.convert(null, Long.class));
    }

    @Test
    void refusesTextAStoreCannotHold() {
        for (String bad : List.of("\\u0000", "secret\\u0000", "\\ud800", "\\udc00x")) {
            String geojson = collection(feature(POINT, "{\"ok\":\"\\ud83c\\udf0a\\n\\u0001\"}"), feature(POINT, "{\"Tên\":\"" + bad + "\"}"));
            String message = assertThrows(ToolException.class, () -> GeoJsonTable.parse(read(geojson), 10)).getMessage();
            assertTrue(message.startsWith("features[1] property 'ten' holds "), message);
            assertFalse(message.contains("secret"), message);
        }
        assertEquals(1, GeoJsonTable.parse(read(collection(feature(POINT, "{\"ok\":\"\\ud83c\\udf0a\\n\\u0001\"}"))), 10).rows().size());
    }
}
