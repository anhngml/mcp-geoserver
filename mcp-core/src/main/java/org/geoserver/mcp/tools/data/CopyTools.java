package org.geoserver.mcp.tools.data;

import io.modelcontextprotocol.spec.McpSchema;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import org.geoserver.catalog.Catalog;
import org.geoserver.catalog.CatalogBuilder;
import org.geoserver.catalog.DataStoreInfo;
import org.geoserver.catalog.FeatureTypeInfo;
import org.geoserver.catalog.LayerInfo;
import org.geoserver.catalog.ProjectionPolicy;
import org.geoserver.catalog.ResourceInfo;
import org.geoserver.catalog.StoreInfo;
import org.geoserver.catalog.StyleInfo;
import org.geoserver.catalog.WorkspaceInfo;
import org.geoserver.catalog.impl.ModificationProxy;
import org.geoserver.config.GeoServerDataDirectory;
import org.geoserver.mcp.tool.Args;
import org.geoserver.mcp.tool.GsTool;
import org.geoserver.mcp.tool.Keys;
import org.geoserver.mcp.tool.Schema;
import org.geoserver.mcp.tool.ToolContext;
import org.geoserver.mcp.tool.ToolException;
import org.geoserver.mcp.tools.catalog.Views;
import org.geoserver.platform.resource.Resource;
import org.geoserver.security.decorators.ReadOnlyDataStore;
import org.geoserver.security.decorators.SecuredLayerInfo;
import org.geotools.api.data.DataStore;
import org.geotools.api.data.FeatureWriter;
import org.geotools.api.data.SimpleFeatureSource;
import org.geotools.api.data.Transaction;
import org.geotools.api.feature.simple.SimpleFeature;
import org.geotools.api.feature.simple.SimpleFeatureType;
import org.geotools.api.feature.type.AttributeDescriptor;
import org.geotools.api.feature.type.GeometryDescriptor;
import org.geotools.data.DefaultTransaction;
import org.geotools.data.simple.SimpleFeatureIterator;
import org.geotools.feature.NameImpl;
import org.geotools.feature.simple.SimpleFeatureTypeBuilder;
import org.geotools.util.factory.Hints;

public class CopyTools {
    static final String STYLE_PREFIX = "published_";
    private static final Logger LOG = org.geotools.util.logging.Logging.getLogger(CopyTools.class);
    private static final String NOT_FOUND = "not_found: ";
    private static final String NOT_VECTOR = "not_vector: ";
    private static final String NOT_WRITABLE = "not_writable: ";
    private static final String NAME_TAKEN = "name_taken: ";
    private static final String COPY_FAILED = "copy_failed: ";
    // With 13 digits of time, "spatial_<table>" stays within the 63 bytes PostgreSQL keeps of an index name, so two copies never share one.
    private static final int MAX_STEM = 40;
    private static final Pattern STAMP = Pattern.compile("_\\d{13}");
    private static final Object ONE_AT_A_TIME = new Object();
    private static long lastStamp;

    private final Catalog catalog;

    public CopyTools(Catalog catalog) {
        this.catalog = catalog;
    }

    public List<GsTool> tools() {
        return List.of(copyLayer());
    }

    GsTool copyLayer() {
        return new GsTool() {
            public McpSchema.Tool definition() {
                return McpSchema.Tool.builder("gs_copy_layer", Schema.object()
                        .string(Keys.LAYER, "Vector layer to copy, workspace:name", true)
                        .string(Keys.WORKSPACE, "Target workspace", true)
                        .string(Keys.STORE, "Writable vector store of the target workspace", true).build())
                        .description("Copy a layer with its data and style to another workspace, under the same name. "
                                + "Replaces a layer of that name in the same store, never one of another store").build();
            }
            public Object call(ToolContext ctx, Args args) throws Exception {
                String layer = args.string(Keys.LAYER);
                String workspace = args.string(Keys.WORKSPACE);
                String store = args.string(Keys.STORE);
                synchronized (ONE_AT_A_TIME) {
                    return copy(source(layer), store(workspace, store));
                }
            }
        };
    }

    private interface Step {
        void run() throws IOException;
    }

    /** What to do, last first, to bring back the state before the call. */
    private static final class Undo {
        private final Deque<Step> steps = new ArrayDeque<>();

        void add(Step step) {
            steps.push(step);
        }

        boolean run() {
            boolean clean = true;
            while (!steps.isEmpty()) {
                try {
                    steps.pop().run();
                } catch (IOException | RuntimeException e) {
                    LOG.log(Level.SEVERE, "gs_copy_layer could not undo a step", e);
                    clean = false;
                }
            }
            return clean;
        }
    }

    private LayerInfo source(String name) {
        LayerInfo layer = name.matches("[^:]+:[^:]+") ? catalog.getLayerByName(name) : null;
        if (layer == null || !layer.enabled()) throw new ToolException(NOT_FOUND + "no such layer; pass workspace:name");
        if (!(layer.getResource() instanceof FeatureTypeInfo)) throw new ToolException(NOT_VECTOR + "only vector layers can be copied");
        return layer;
    }

    private DataStoreInfo store(String workspace, String name) {
        WorkspaceInfo ws = catalog.getWorkspaceByName(workspace);
        StoreInfo store = ws == null ? null : catalog.getStoreByName(ws, name, StoreInfo.class);
        if (store == null) throw new ToolException(NOT_FOUND + "no such target store");
        if (store instanceof DataStoreInfo vector) return vector;
        throw new ToolException(NOT_WRITABLE + "the target store does not hold vector tables");
    }

    // DataStoreInfo.getDataStore applies the caller's workspace rules; ResourcePool.getDataStore returns the raw store and skips them.
    private static DataStore writable(DataStoreInfo store) {
        try {
            if (store.getDataStore(null) instanceof DataStore target && !(target instanceof ReadOnlyDataStore)) return target;
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, "gs_copy_layer cannot open the target store", e);
            throw new ToolException(COPY_FAILED + "the target store cannot be opened; nothing changed");
        }
        throw new ToolException(NOT_WRITABLE + "you cannot write to the target store");
    }

    private Map<String, Object> copy(LayerInfo from, DataStoreInfo store) {
        DataStore target = writable(store);
        LayerInfo old = replaceable(from, store);
        SimpleFeatureSource data = data((FeatureTypeInfo) from.getResource());
        Undo undo = new Undo();
        String step = "creating the table";
        try {
            SimpleFeatureType type = tableType(from, data.getSchema());
            String table = type.getTypeName();
            undo.add(() -> dropTable(target, table));
            target.createSchema(type);
            step = "copying the features";
            long features = insert(data, target, type);
            step = "publishing the layer";
            LayerInfo copy = describe(from, store, table);
            copyStyle(from, copy, store.getWorkspace(), undo);
            if (old != null) unpublish(old, undo);
            publish(copy, undo);
            Map<String, Object> out = Views.published(copy, old == null, old == null ? List.of() : dropOldTable(old, store, target));
            out.put("features", features);
            return out;
        } catch (IOException | RuntimeException e) {
            String failed = step;
            LOG.log(Level.WARNING, e, () -> "gs_copy_layer failed while " + failed + " for " + from.prefixedName());
            String left = undo.run() ? "nothing changed" : "not everything could be undone, ask an administrator to check the target layer";
            throw new ToolException(COPY_FAILED + "failed while " + step + "; " + left);
        }
    }

    /** The layer the copy replaces, or null when the name is free. */
    private LayerInfo replaceable(LayerInfo from, DataStoreInfo store) {
        WorkspaceInfo ws = store.getWorkspace();
        String name = from.getName();
        ResourceInfo resource = catalog.getResourceByName(ws.getName(), name, ResourceInfo.class);
        LayerInfo layer = catalog.getLayerByName(ws.getName() + ":" + name);
        boolean ours = resource != null && layer != null && resource.getStore().getId().equals(store.getId())
                && !resource.getId().equals(from.getResource().getId());
        if (ours) {
            // A rule on this layer alone can be stricter than the one on its workspace; the catalog then hands out a secured wrapper.
            if (layer instanceof SecuredLayerInfo) throw new ToolException(NOT_WRITABLE + "you cannot replace the layer of this name");
            return layer;
        }
        if (resource != null || layer != null || catalog.getLayerGroupByName(ws, name) != null) {
            throw new ToolException(NAME_TAKEN + "the target workspace has another layer of this name");
        }
        return null;
    }

    private static SimpleFeatureSource data(FeatureTypeInfo from) {
        Object source;
        try {
            source = from.getFeatureSource(null, null);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "gs_copy_layer cannot read " + from.prefixedName());
            throw new ToolException(COPY_FAILED + "the layer cannot be read; nothing changed");
        }
        if (source instanceof SimpleFeatureSource simple && simple.getSchema().getGeometryDescriptor() != null) return simple;
        throw new ToolException(NOT_VECTOR + "only layers with one geometry and plain attributes can be copied");
    }

    private static SimpleFeatureType tableType(LayerInfo from, SimpleFeatureType schema) {
        SimpleFeatureTypeBuilder builder = new SimpleFeatureTypeBuilder();
        builder.setName(stem(from.getName()) + "_" + stamp());
        for (AttributeDescriptor d : schema.getAttributeDescriptors()) {
            Class<?> binding = d.getType().getBinding();
            if (d instanceof GeometryDescriptor g) {
                Object dimension = g.getUserData().get(Hints.COORDINATE_DIMENSION);
                if (dimension != null) builder.userData(Hints.COORDINATE_DIMENSION, dimension);
                builder.add(g.getLocalName(), binding,
                        g.getCoordinateReferenceSystem() == null ? ((FeatureTypeInfo) from.getResource()).getCRS() : g.getCoordinateReferenceSystem());
            } else {
                builder.add(d.getLocalName(), binding);
            }
        }
        builder.setDefaultGeometry(schema.getGeometryDescriptor().getLocalName());
        return builder.buildFeatureType();
    }

    private static String stem(String layer) {
        return layer.substring(0, Math.min(layer.length(), MAX_STEM)).replaceAll("[^A-Za-z0-9_]", "_");
    }

    static synchronized long stamp() {
        lastStamp = Math.max(System.currentTimeMillis(), lastStamp + 1);
        return lastStamp;
    }

    private static long insert(SimpleFeatureSource data, DataStore target, SimpleFeatureType type) throws IOException {
        long count = 0;
        try (Transaction transaction = new DefaultTransaction("gs_copy_layer")) {
            try (SimpleFeatureIterator from = data.getFeatures().features();
                    FeatureWriter<SimpleFeatureType, SimpleFeature> to = target.getFeatureWriterAppend(type.getTypeName(), transaction)) {
                while (from.hasNext()) {
                    SimpleFeature feature = from.next();
                    SimpleFeature row = to.next();
                    for (AttributeDescriptor d : type.getAttributeDescriptors()) row.setAttribute(d.getLocalName(), feature.getAttribute(d.getLocalName()));
                    to.write();
                    count++;
                }
            } catch (IOException | RuntimeException e) {
                transaction.rollback();
                throw e;
            }
            transaction.commit();
        }
        return count;
    }

    private LayerInfo describe(LayerInfo from, DataStoreInfo store, String table) throws IOException {
        CatalogBuilder builder = new CatalogBuilder(catalog);
        builder.setWorkspace(store.getWorkspace());
        builder.setStore(store);
        ResourceInfo source = from.getResource();
        try {
            FeatureTypeInfo ft = builder.buildFeatureType(new NameImpl(table));
            ft.setName(from.getName());
            ft.setTitle(source.getTitle());
            ft.setAbstract(source.getAbstract());
            ft.getKeywords().clear();
            ft.getKeywords().addAll(source.getKeywords());
            ft.setSRS(source.getSRS());
            ft.setProjectionPolicy(ProjectionPolicy.FORCE_DECLARED);
            builder.setupBounds(ft);
            if (ft.getNativeBoundingBox() == null || ft.getNativeBoundingBox().isEmpty()) {
                ft.setNativeBoundingBox(source.getNativeBoundingBox());
                ft.setLatLonBoundingBox(source.getLatLonBoundingBox());
            }
            LayerInfo layer = builder.buildLayer(ft);
            layer.setAttribution(from.getAttribution());
            return layer;
        } catch (IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private void copyStyle(LayerInfo from, LayerInfo to, WorkspaceInfo ws, Undo undo) throws IOException {
        for (StyleInfo style : from.getStyles()) if (style.getWorkspace() == null) to.getStyles().add(style);
        StyleInfo source = from.getDefaultStyle();
        if (source == null) return;
        to.setDefaultStyle(source.getWorkspace() == null ? source : privateStyle(source, STYLE_PREFIX + from.getName(), ws, undo));
    }

    private StyleInfo privateStyle(StyleInfo source, String name, WorkspaceInfo ws, Undo undo) throws IOException {
        byte[] body = read(source);
        StyleInfo style = catalog.getStyleByName(ws, name);
        if (style == null) {
            StyleInfo made = catalog.getFactory().createStyle();
            made.setName(name);
            made.setWorkspace(ws);
            made.setFilename(name + source.getFilename().substring(source.getFilename().lastIndexOf('.')));
            // The file goes first: removing the style would only rename it.
            undo.add(() -> {
                if (catalog.getStyleByName(ws, name) != null) catalog.remove(made);
            });
            undo.add(() -> file(made).delete());
            write(made, source, body);
            catalog.add(made);
            return made;
        }
        byte[] before = read(style);
        StyleInfo previous = catalog.getFactory().createStyle();
        previous.setFormat(style.getFormat());
        previous.setFormatVersion(style.getFormatVersion());
        undo.add(() -> {
            write(style, previous, before);
            catalog.save(style);
        });
        write(style, source, body);
        catalog.save(style);
        return style;
    }

    private void write(StyleInfo style, StyleInfo like, byte[] body) throws IOException {
        style.setFormat(like.getFormat());
        style.setFormatVersion(like.getFormatVersion());
        catalog.getResourcePool().writeStyle(style, new ByteArrayInputStream(body));
    }

    private Resource file(StyleInfo style) {
        return new GeoServerDataDirectory(catalog.getResourceLoader()).style(style);
    }

    private byte[] read(StyleInfo style) throws IOException {
        try (InputStream in = file(style).in()) {
            return in.readAllBytes();
        }
    }

    // Only the stored objects can be added again: a catalog does not take back the proxies it hands out.
    private void unpublish(LayerInfo layer, Undo undo) {
        FeatureTypeInfo ft = (FeatureTypeInfo) layer.getResource();
        LayerInfo storedLayer = ModificationProxy.unwrap(layer);
        ResourceInfo storedResource = ModificationProxy.unwrap(ft);
        catalog.remove(layer);
        undo.add(() -> catalog.add(storedLayer));
        catalog.remove(ft);
        undo.add(() -> catalog.add(storedResource));
    }

    private void publish(LayerInfo layer, Undo undo) {
        FeatureTypeInfo ft = (FeatureTypeInfo) layer.getResource();
        catalog.add(ft);
        undo.add(() -> catalog.remove(ft));
        catalog.add(layer);
        undo.add(() -> catalog.remove(layer));
    }

    /** Only a table an earlier copy made and no other layer shows; the new layer is out by now, so a failure is a warning. */
    private List<String> dropOldTable(LayerInfo old, DataStoreInfo store, DataStore target) {
        String table = old.getResource().getNativeName();
        String stem = stem(old.getName());
        List<String> warnings = new ArrayList<>();
        if (!table.startsWith(stem) || !STAMP.matcher(table.substring(stem.length())).matches()) return warnings;
        try {
            if (catalog.getFeatureTypesByDataStore(store).stream().noneMatch(ft -> table.equals(ft.getNativeName()))) dropTable(target, table);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "gs_copy_layer cannot remove the replaced table " + table);
            warnings.add("The replaced table '" + table + "' could not be removed");
        }
        return warnings;
    }

    private static void dropTable(DataStore target, String table) throws IOException {
        if (Arrays.asList(target.getTypeNames()).contains(table)) target.removeSchema(table);
    }
}
