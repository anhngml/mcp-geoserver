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
import org.geoserver.catalog.DataStoreInfo;
import org.geoserver.catalog.FeatureTypeInfo;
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
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,62}");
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
                        .string("name", "New table and layer name: a-z, 0-9, _, starts with a letter", true)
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
                    throw new ToolException("name must start with a-z and hold only a-z, 0-9 and _, at most 63 characters");
                }
                WorkspaceInfo ws = Lookups.workspace(catalog, args.string(Keys.WORKSPACE));
                if (!(Lookups.store(catalog, ws.getName(), args.string(Keys.STORE)) instanceof DataStoreInfo store)) {
                    throw new ToolException("gs_import_features works on vector stores only");
                }
                if (!args.has(GEOJSON)) throw new ToolException("Missing required argument '" + GEOJSON + "'");
                DataStore target = writable(store);
                GeoJsonTable table = GeoJsonTable.parse(args.map(GEOJSON), ctx.settings().maxFeatures());
                LayerTools.VectorRequest request = new LayerTools.VectorRequest(name, null, args.string(Keys.TITLE, null), null, false, null,
                        args.string(Keys.ABSTRACT, null), args.strings(KEYWORDS));
                return load(ctx, store, target, table, request);
            }
        };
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
        String step = "writing the features";
        try {
            insert(target, type, table);
            step = "publishing the layer";
            Map<String, Object> out = layers.publishVector(ctx, store, request);
            if (!Boolean.TRUE.equals(out.get(Keys.CREATED)) || out.containsKey("warnings")) {
                throw new IllegalStateException("Incomplete layer: " + out.get("warnings"));
            }
            out.put("features", table.rows().size());
            out.put("columns", table.columns().stream().map(ImportTools::view).toList());
            return out;
        } catch (Exception e) {
            throw undo(store, target, name, step, e);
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

    // One at a time: a failed createSchema can leave a table behind, and only the absence checked just before tells whose table it is.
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
            throw undo(store, target, name, "creating the table", e);
        }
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

    private ToolException undo(DataStoreInfo store, DataStore target, String name, String step, Exception cause) {
        LOG.log(Level.WARNING, cause, () -> "gs_import_features failed while " + step + " " + name + " in " + label(store));
        String left = "nothing was kept";
        try {
            for (FeatureTypeInfo ft : catalog.getFeatureTypesByDataStore(store)) {
                if (name.equals(ft.getName())) removeLayers(ft);
            }
            if (Arrays.asList(target.getTypeNames()).contains(name)) target.removeSchema(name);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "Cannot remove " + name + " from " + label(store));
            left = "'" + name + "' could not be removed, ask an administrator to remove it";
        }
        return new ToolException("Import failed while " + step + "; " + left);
    }

    private void removeLayers(FeatureTypeInfo ft) {
        for (LayerInfo layer : catalog.getLayers(ft)) catalog.remove(layer);
        catalog.remove(ft);
    }

    private static String label(DataStoreInfo store) {
        return store.getWorkspace().getName() + ":" + store.getName();
    }
}
