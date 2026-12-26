package org.geoserver.mcp.tools.data;

import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import org.geoserver.catalog.Catalog;
import org.geoserver.catalog.CatalogInfo;
import org.geoserver.catalog.DataStoreInfo;
import org.geoserver.catalog.LayerInfo;
import org.geoserver.catalog.ResourceInfo;
import org.geoserver.catalog.WorkspaceInfo;
import org.geoserver.mcp.tool.Args;
import org.geoserver.mcp.tool.GsTool;
import org.geoserver.mcp.tool.Keys;
import org.geoserver.mcp.tool.Schema;
import org.geoserver.mcp.tool.ToolContext;
import org.geoserver.mcp.tool.ToolException;
import org.geoserver.mcp.tools.catalog.LayerTools;
import org.geoserver.mcp.tools.catalog.Lookups;
import org.geoserver.security.decorators.ReadOnlyDataStore;
import org.geotools.api.data.DataAccess;
import org.geotools.api.data.DataStore;
import org.geotools.api.data.SimpleFeatureStore;
import org.geotools.api.data.Transaction;
import org.geotools.api.feature.simple.SimpleFeature;
import org.geotools.api.feature.simple.SimpleFeatureType;
import org.geotools.data.DefaultTransaction;
import org.geotools.data.collection.ListFeatureCollection;
import org.geotools.feature.simple.SimpleFeatureBuilder;
import org.geotools.feature.simple.SimpleFeatureTypeBuilder;
import org.geotools.referencing.CRS;

public class ImportTools {
    private static final Logger LOG = org.geotools.util.logging.Logging.getLogger(ImportTools.class);
    // PostgreSQL cuts identifiers at 63 bytes and the store names the spatial index "spatial_<name>_geom": longer names would share an index name.
    private static final int MAX_NAME = 63 - "spatial__geom".length();
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0," + (MAX_NAME - 1) + "}");
    // Tables the stores keep for themselves: they never list them, and read keys from gt_pk_metadata.
    private static final Pattern RESERVED = Pattern.compile("(geometry|geography|raster)_columns|raster_overviews|spatial_ref_sys.*|gt_pk_metadata");
    private static final String GEOJSON = "geojson";
    private static final String KEYWORDS = "keywords";

    private final Catalog catalog;
    private final LayerTools layers;

    public ImportTools(Catalog catalog, LayerTools layers) {
        this.catalog = catalog;
        this.layers = layers;
    }

    public List<GsTool> tools() {
        return List.of(importFeatures());
    }

    GsTool importFeatures() {
        return new GsTool() {
            public McpSchema.Tool definition() {
                return McpSchema.Tool.builder("gs_import_features", Schema.object()
                        .string(Keys.WORKSPACE, null, true)
                        .string(Keys.STORE, "Existing writable vector store", true)
                        .string("name", "New table and layer name: up to " + MAX_NAME + " of a-z, 0-9, _, a letter first", true)
                        .map(GEOJSON, "FeatureCollection in lon/lat; one geometry kind, every feature has a geometry, plain property values", true)
                        .string(Keys.TITLE, null, false)
                        .string(Keys.ABSTRACT, null, false)
                        .stringArray(KEYWORDS, null, false).build())
                        .description("Create a new table from GeoJSON and publish it as a layer; never overwrites. "
                                + "Column names are simplified, see columns in the result").build();
            }
            public Object call(ToolContext ctx, Args args) throws Exception {
                String name = args.string("name");
                if (!NAME.matcher(name).matches()) {
                    throw new ToolException("name must start with a-z and hold only a-z, 0-9 and _, at most " + MAX_NAME + " characters");
                }
                if (RESERVED.matcher(name).matches()) throw new ToolException("name '" + name + "' is reserved by the store; pick another name");
                checkText(args.string(Keys.TITLE, ""), Keys.TITLE);
                checkText(args.string(Keys.ABSTRACT, ""), Keys.ABSTRACT);
                List<String> keywords = keywords(args);
                WorkspaceInfo ws = Lookups.workspace(catalog, args.string(Keys.WORKSPACE));
                if (!(Lookups.store(catalog, ws.getName(), args.string(Keys.STORE)) instanceof DataStoreInfo store)) {
                    throw new ToolException("gs_import_features works on vector stores only");
                }
                if (!args.has(GEOJSON)) throw new ToolException("Missing required argument '" + GEOJSON + "'");
                DataStore target = writable(store);
                GeoJsonTable table = GeoJsonTable.parse(args.map(GEOJSON), ctx.settings().maxFeatures());
                LayerTools.VectorRequest request = new LayerTools.VectorRequest(name, null, args.string(Keys.TITLE, null), null, false, null,
                        args.string(Keys.ABSTRACT, null), keywords);
                return load(ctx, store, target, table, request);
            }
        };
    }

    private static List<String> keywords(Args args) {
        List<String> keywords = args.strings(KEYWORDS);
        for (int i = 0; i < keywords.size(); i++) {
            String where = KEYWORDS + "[" + i + "]";
            if (args.isNull(KEYWORDS, i) || keywords.get(i).isBlank()) throw new ToolException(where + " is empty");
            if (keywords.get(i).indexOf('\\') >= 0) throw new ToolException(where + " holds a backslash");
            checkText(keywords.get(i), where);
        }
        return keywords;
    }

    // The catalog is stored as XML 1.0, which cannot hold these characters.
    private static void checkText(String text, String where) {
        if (text.codePoints().anyMatch(c -> c < ' ' && c != '\t' && c != '\n' && c != '\r' || c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE
                || c == 0xFFFE || c == 0xFFFF)) {
            throw new ToolException(where + " holds a control character or broken text");
        }
    }

    // DataStoreInfo.getDataStore applies the caller's workspace rules; ResourcePool.getDataStore returns the raw store and skips them.
    private static DataStore writable(DataStoreInfo store) {
        DataAccess<?, ?> access;
        try {
            access = store.getDataStore(null);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "Cannot open store " + label(store));
            throw new ToolException("Store '" + label(store) + "' cannot be opened");
        }
        if (access instanceof ReadOnlyDataStore) throw new ToolException("You have no write access to workspace '" + store.getWorkspace().getName() + "'");
        if (access instanceof DataStore writable) return writable;
        throw new ToolException("Store '" + label(store) + "' cannot hold new tables");
    }

    private Map<String, Object> load(ToolContext ctx, DataStoreInfo store, DataStore target, GeoJsonTable table, LayerTools.VectorRequest request) throws Exception {
        String name = request.nativeName();
        SimpleFeatureType type = featureType(name, table);
        createTable(store, target, type);
        List<CatalogInfo> added = new ArrayList<>();
        String step = "writing the features";
        try {
            insert(target, type, table);
            step = "publishing the layer";
            Map<String, Object> out = layers.publishVector(ctx, store, request, added);
            if (!Boolean.TRUE.equals(out.get(Keys.CREATED)) || out.containsKey("warnings")) {
                throw new IllegalStateException("Incomplete layer: " + out.get("warnings"));
            }
            out.put("features", table.rows().size());
            out.put("columns", table.columns().stream().map(ImportTools::view).toList());
            return out;
        } catch (Exception e) {
            throw undo(store, target, name, added, step, e);
        }
    }

    private static Map<String, Object> view(GeoJsonTable.Column c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("property", c.property());
        m.put("name", c.name());
        m.put("type", c.type().getSimpleName());
        return m;
    }

    private static SimpleFeatureType featureType(String name, GeoJsonTable table) throws Exception {
        SimpleFeatureTypeBuilder builder = new SimpleFeatureTypeBuilder();
        builder.setName(name);
        builder.add(GeoJsonTable.GEOM, table.geometryType(), CRS.decode("EPSG:4326", true));
        for (GeoJsonTable.Column c : table.columns()) builder.add(c.name(), c.type());
        return builder.buildFeatureType();
    }

    // One at a time, so that the second of two equal calls hears that the name is taken. Another process can still win the name after the check.
    private synchronized void createTable(DataStoreInfo store, DataStore target, SimpleFeatureType type) {
        String name = type.getTypeName();
        String ws = store.getWorkspace().getName();
        if (catalog.getResourceByName(ws, name, ResourceInfo.class) != null || catalog.getLayerByName(ws + ":" + name) != null
                || catalog.getLayerGroupByName(ws, name) != null) {
            throw new ToolException("'" + ws + ":" + name + "' already exists; pick another name");
        }
        if (hasTable(store, target, name)) {
            throw new ToolException("Store '" + label(store) + "' already has a table '" + name + "'; pick another name");
        }
        try {
            target.createSchema(type);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "gs_import_features failed while creating the table " + name + " in " + label(store));
            throw new ToolException("Import failed while creating the table; " + leftover(target, name));
        }
    }

    // A failed createSchema does not tell whose table is there now, this call's or that of another process, so the table stays.
    private static String leftover(DataStore target, String name) {
        try {
            if (!Arrays.asList(target.getTypeNames()).contains(name)) return "nothing was kept";
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "Cannot check for a table " + name);
            return "a table '" + name + "' may be left; pick another name";
        }
        return "a table '" + name + "' is there now, from this or another import, and was not removed; pick another name";
    }

    private static boolean hasTable(DataStoreInfo store, DataStore target, String name) {
        try {
            return Arrays.asList(target.getTypeNames()).contains(name);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "Cannot list the tables of " + label(store));
            throw new ToolException("Store '" + label(store) + "' cannot be read");
        }
    }

    private static void insert(DataStore target, SimpleFeatureType type, GeoJsonTable table) throws IOException {
        List<SimpleFeature> features = new ArrayList<>();
        SimpleFeatureBuilder builder = new SimpleFeatureBuilder(type);
        for (GeoJsonTable.Row row : table.rows()) {
            builder.add(row.geometry());
            builder.addAll(row.values());
            features.add(builder.buildFeature(null));
        }
        SimpleFeatureStore writer = (SimpleFeatureStore) target.getFeatureSource(type.getTypeName());
        try (Transaction transaction = new DefaultTransaction("gs_import_features")) {
            writer.setTransaction(transaction);
            try {
                writer.addFeatures(new ListFeatureCollection(type, features));
                transaction.commit();
            } catch (IOException | RuntimeException e) {
                transaction.rollback();
                throw e;
            }
        }
    }

    /** Only for a table this call has created. */
    private ToolException undo(DataStoreInfo store, DataStore target, String name, List<CatalogInfo> added, String step, Exception cause) {
        LOG.log(Level.WARNING, cause, () -> "gs_import_features failed while " + step + " " + name + " in " + label(store));
        String left = "nothing was kept";
        try {
            for (int i = added.size() - 1; i >= 0; i--) remove(added.get(i));
            target.removeSchema(name);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "Cannot remove " + name + " from " + label(store));
            left = "'" + name + "' could not be removed, ask an administrator to remove it";
        }
        return new ToolException("Import failed while " + step + "; " + left);
    }

    private void remove(CatalogInfo info) {
        if (info instanceof LayerInfo layer) catalog.remove(layer);
        else if (info instanceof ResourceInfo resource) catalog.remove(resource);
    }

    private static String label(DataStoreInfo store) {
        return store.getWorkspace().getName() + ":" + store.getName();
    }
}
