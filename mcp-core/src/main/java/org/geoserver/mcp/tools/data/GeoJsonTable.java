package org.geoserver.mcp.tools.data;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.geoserver.mcp.tool.ToolException;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.MultiLineString;
import org.locationtech.jts.geom.MultiPoint;
import org.locationtech.jts.geom.MultiPolygon;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.Polygon;

/** A GeoJSON FeatureCollection checked and laid out as one table: one geometry family, typed columns, safe column names. */
record GeoJsonTable(Class<? extends Geometry> geometryType, List<Column> columns, List<Row> rows) {

    record Column(String property, String name, Class<?> type) {}

    record Row(Geometry geometry, List<Object> values) {}

    static final String FID = "fid";
    static final String GEOM = "geom";
    static final int MAX_COLUMNS = 50;
    static final int MAX_NAME = 63;

    private static final int MIN_RING_POSITIONS = 4;
    private static final String FEATURES = "features";
    // PostgreSQL refuses a table with a column named like one of its system columns.
    private static final Set<String> RESERVED = Set.of(FID, GEOM, "tableoid", "xmin", "cmin", "xmax", "cmax", "ctid");
    private static final Pattern LON_LAT_CRS = Pattern.compile(
            "(urn:ogc:def:crs:|https?://www\\.opengis\\.net/def/crs/)?(EPSG[:/]([0-9.]*[:/])?4326|(OGC[:/]([0-9.]*[:/])?)?CRS84)", Pattern.CASE_INSENSITIVE);
    private static final List<Class<? extends Geometry>> SINGLE = List.of(Point.class, LineString.class, Polygon.class);
    private static final List<Class<? extends Geometry>> MULTI = List.of(MultiPoint.class, MultiLineString.class, MultiPolygon.class);
    private static final GeometryFactory GEOMETRIES = new GeometryFactory();

    static GeoJsonTable parse(Map<String, Object> geojson, int maxFeatures) {
        if (!"FeatureCollection".equals(geojson.get("type")) || !(geojson.get(FEATURES) instanceof List<?> features)) {
            throw new ToolException("geojson must be a FeatureCollection with a features array");
        }
        if (features.isEmpty()) throw new ToolException("geojson has no features");
        if (features.size() > maxFeatures) {
            throw new ToolException("geojson has " + features.size() + " features; at most " + maxFeatures + " per call");
        }
        checkCrs(geojson, "geojson");
        List<Geometry> geometries = new ArrayList<>();
        List<Map<?, ?>> properties = new ArrayList<>();
        Set<String> keys = new LinkedHashSet<>();
        for (int i = 0; i < features.size(); i++) {
            String where = FEATURES + "[" + i + "]";
            if (!(features.get(i) instanceof Map<?, ?> feature) || !"Feature".equals(feature.get("type"))) {
                throw new ToolException(where + " is not a Feature");
            }
            checkCrs(feature, where);
            geometries.add(geometry(feature.get("geometry"), where));
            properties.add(properties(feature.get("properties"), where, keys));
        }
        if (keys.size() > MAX_COLUMNS) throw new ToolException("geojson has " + keys.size() + " different properties; at most " + MAX_COLUMNS);
        Class<? extends Geometry> type = geometryType(geometries);
        List<Column> columns = columns(keys, properties);
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < geometries.size(); i++) {
            Map<?, ?> source = properties.get(i);
            List<Object> values = new ArrayList<>();
            for (Column c : columns) values.add(convert(source.get(c.property()), c.type()));
            rows.add(new Row(promote(geometries.get(i), type), values));
        }
        return new GeoJsonTable(type, columns, rows);
    }

    private static Map<?, ?> properties(Object raw, String where, Set<String> keys) {
        if (raw == null) return Map.of();
        if (!(raw instanceof Map<?, ?> properties)) throw new ToolException(where + " has properties that are not an object");
        properties.forEach((key, value) -> {
            if (value instanceof Map<?, ?> || value instanceof Collection<?>) {
                throw new ToolException(where + " property '" + columnName(String.valueOf(key)) + "' is an object or an array; use plain values");
            }
            if (value instanceof Number n && !Double.isFinite(n.doubleValue())) {
                throw new ToolException(where + " property '" + columnName(String.valueOf(key)) + "' is a number out of range");
            }
            if (value instanceof String s && !storable(s)) {
                throw new ToolException(where + " property '" + columnName(String.valueOf(key)) + "' holds a NUL character or broken text");
            }
            keys.add(String.valueOf(key));
        });
        return properties;
    }

    // PostgreSQL text holds neither NUL nor half of a surrogate pair.
    private static boolean storable(String s) {
        return s.codePoints().noneMatch(c -> c == 0 || c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE);
    }

    private static List<Column> columns(Set<String> keys, List<Map<?, ?>> properties) {
        Map<String, String> names = columnNames(keys);
        List<Column> out = new ArrayList<>();
        for (String key : keys) {
            List<Object> values = new ArrayList<>();
            for (Map<?, ?> p : properties) values.add(p.get(key));
            out.add(new Column(key, names.get(key), columnType(values)));
        }
        return out;
    }

    static Class<?> columnType(Collection<?> values) {
        List<?> present = values.stream().filter(v -> v != null).toList();
        if (present.isEmpty()) return String.class;
        if (present.stream().allMatch(Boolean.class::isInstance)) return Boolean.class;
        if (present.stream().allMatch(GeoJsonTable::isLong)) return Long.class;
        if (present.stream().allMatch(Number.class::isInstance)) return Double.class;
        return String.class;
    }

    private static boolean isLong(Object v) {
        return v instanceof Integer || v instanceof Long || (v instanceof BigInteger b && b.bitLength() < Long.SIZE);
    }

    static Object convert(Object v, Class<?> type) {
        if (v == null || type == Boolean.class) return v;
        if (type == Long.class) return ((Number) v).longValue();
        if (type == Double.class) return ((Number) v).doubleValue();
        return v instanceof Double d ? BigDecimal.valueOf(d).toPlainString() : v.toString();
    }

    static Map<String, String> columnNames(Collection<String> properties) {
        Set<String> used = new HashSet<>(RESERVED);
        Map<String, String> out = new LinkedHashMap<>();
        for (String property : properties) {
            String base = columnName(property);
            String name = base;
            for (int n = 2; !used.add(name); n++) {
                String suffix = "_" + n;
                name = base.substring(0, Math.min(base.length(), MAX_NAME - suffix.length())) + suffix;
            }
            out.put(property, name);
        }
        return out;
    }

    private static String columnName(String property) {
        String name = Normalizer.normalize(property, Normalizer.Form.NFD).replaceAll("\\p{M}+", "")
                .replace('\u0111', 'd').replace('\u0110', 'd')
                .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        if (name.isEmpty()) return "_";
        return name.substring(0, Math.min(name.length(), MAX_NAME));
    }

    private static void checkCrs(Map<?, ?> holder, String where) {
        Object crs = holder.get("crs");
        if (crs == null) return;
        Object name = crs instanceof Map<?, ?> c && c.get("properties") instanceof Map<?, ?> p ? p.get("name") : null;
        if (!(name instanceof String s) || !LON_LAT_CRS.matcher(s).matches()) {
            throw new ToolException(where + " declares a crs other than EPSG:4326 or CRS84; reproject to lon/lat first");
        }
    }

    private static Geometry geometry(Object raw, String where) {
        if (!(raw instanceof Map<?, ?> g)) throw new ToolException(where + " has no geometry");
        checkCrs(g, where);
        Object coordinates = g.get("coordinates");
        try {
            return switch (String.valueOf(g.get("type"))) {
                case "Point" -> point(coordinates, where);
                case "LineString" -> line(coordinates, where);
                case "Polygon" -> polygon(coordinates, where);
                case "MultiPoint" -> GEOMETRIES.createMultiPoint(
                        items(coordinates, where).stream().map(c -> point(c, where)).toArray(Point[]::new));
                case "MultiLineString" -> GEOMETRIES.createMultiLineString(
                        items(coordinates, where).stream().map(c -> line(c, where)).toArray(LineString[]::new));
                case "MultiPolygon" -> GEOMETRIES.createMultiPolygon(
                        items(coordinates, where).stream().map(c -> polygon(c, where)).toArray(Polygon[]::new));
                default -> throw new ToolException(where + " has an unsupported geometry type; use points, lines or polygons");
            };
        } catch (IllegalArgumentException e) {
            throw new ToolException(where + " has a line with fewer than 2 positions or a ring that is not closed");
        }
    }

    private static List<?> items(Object raw, String where) {
        if (raw instanceof List<?> list && !list.isEmpty()) return list;
        throw new ToolException(where + " has empty or malformed coordinates");
    }

    private static Point point(Object raw, String where) {
        return GEOMETRIES.createPoint(position(raw, where));
    }

    private static LineString line(Object raw, String where) {
        return GEOMETRIES.createLineString(positions(raw, where));
    }

    private static Polygon polygon(Object raw, String where) {
        LinearRing[] rings = items(raw, where).stream().map(r -> ring(r, where)).toArray(LinearRing[]::new);
        return GEOMETRIES.createPolygon(rings[0], java.util.Arrays.copyOfRange(rings, 1, rings.length));
    }

    private static LinearRing ring(Object raw, String where) {
        Coordinate[] positions = positions(raw, where);
        if (positions.length < MIN_RING_POSITIONS) throw new ToolException(where + " has a ring with fewer than " + MIN_RING_POSITIONS + " positions");
        return GEOMETRIES.createLinearRing(positions);
    }

    private static Coordinate[] positions(Object raw, String where) {
        return items(raw, where).stream().map(p -> position(p, where)).toArray(Coordinate[]::new);
    }

    private static Coordinate position(Object raw, String where) {
        List<?> p = items(raw, where);
        if (p.size() < 2 || !(p.get(0) instanceof Number x) || !(p.get(1) instanceof Number y)) {
            throw new ToolException(where + " has empty or malformed coordinates");
        }
        double lon = x.doubleValue();
        double lat = y.doubleValue();
        if (!(Math.abs(lon) <= 180 && Math.abs(lat) <= 90)) {
            throw new ToolException(where + " has coordinates outside longitude -180..180, latitude -90..90");
        }
        return new Coordinate(lon, lat);
    }

    private static Class<? extends Geometry> geometryType(List<Geometry> geometries) {
        int family = geometries.get(0).getDimension();
        boolean multi = false;
        for (Geometry g : geometries) {
            if (g.getDimension() != family) throw new ToolException("geojson mixes points, lines and polygons; import each kind as its own layer");
            multi |= MULTI.contains(g.getClass());
        }
        return (multi ? MULTI : SINGLE).get(family);
    }

    private static Geometry promote(Geometry g, Class<? extends Geometry> type) {
        if (type.isInstance(g)) return g;
        return switch (g.getDimension()) {
            case 0 -> GEOMETRIES.createMultiPoint(new Point[] {(Point) g});
            case 1 -> GEOMETRIES.createMultiLineString(new LineString[] {(LineString) g});
            default -> GEOMETRIES.createMultiPolygon(new Polygon[] {(Polygon) g});
        };
    }
}
