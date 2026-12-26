package org.geoserver.mcp.tools.data;

import io.modelcontextprotocol.spec.McpSchema;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.geoserver.catalog.AttributeTypeInfo;
import org.geoserver.catalog.Catalog;
import org.geoserver.catalog.CatalogBuilder;
import org.geoserver.catalog.DataStoreInfo;
import org.geoserver.catalog.FeatureTypeInfo;
import org.geoserver.catalog.LayerGroupHelper;
import org.geoserver.catalog.LayerGroupInfo;
import org.geoserver.catalog.LayerInfo;
import org.geoserver.catalog.ProjectionPolicy;
import org.geoserver.catalog.ResourceInfo;
import org.geoserver.catalog.StoreInfo;
import org.geoserver.catalog.StyleInfo;
import org.geoserver.catalog.WorkspaceInfo;
import org.geoserver.config.GeoServerDataDirectory;
import org.geoserver.mcp.tool.Args;
import org.geoserver.mcp.tool.GsTool;
import org.geoserver.mcp.tool.Keys;
import org.geoserver.mcp.tool.Schema;
import org.geoserver.mcp.tool.ToolContext;
import org.geoserver.mcp.tool.ToolException;
import org.geoserver.mcp.tools.catalog.Views;
import org.geoserver.platform.GeoServerExtensions;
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
import org.geotools.data.DataUtilities;
import org.geotools.filter.text.cql2.CQLException;
import org.geotools.filter.text.ecql.ECQL;
import org.geotools.jdbc.VirtualTable;
import org.geotools.util.factory.Hints;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;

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
    private static final String CREATING = "creating the table";
    private static final Object ONE_AT_A_TIME = new Object();
    // The marks of what this tool made: on a layer the table, on a style the layer. Nothing without its mark is changed or removed.
    private static final String TABLE_MARK = "gs_copy_layer.table";
    private static final String STYLE_MARK = "gs_copy_layer.layer";
    // The types a database gives and takes back alike. A type it cannot write, such as uuid, breaks the table or every insert.
    private static final Set<Class<?>> PLAIN_TYPES = Set.of(String.class, Integer.class, Long.class, Short.class, Double.class, Float.class, BigDecimal.class,
            Boolean.class, java.util.Date.class, java.sql.Date.class, java.sql.Time.class, java.sql.Timestamp.class, byte[].class);
    static long lastStamp;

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

    /**
     * What to do, last first, to bring back the state before the call. A step is added before the work it undoes, which may fail halfway, so it looks at
     * what is there.
     */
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
                } catch (IOException | RuntimeException | Error e) {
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
        checkStyle(from, store.getWorkspace());
        SimpleFeatureSource data = data((FeatureTypeInfo) from.getResource());
        Undo undo = new Undo();
        String step = CREATING;
        try {
            SimpleFeatureType type = tableType(from, data.getSchema(), Arrays.asList(target.getTypeNames()));
            String table = type.getTypeName();
            undo.add(() -> dropTable(target, table));
            target.createSchema(type);
            step = "copying the features";
            long features = insert(data, target, type);
            step = "publishing the layer";
            LayerInfo copy = describe(from, store, table);
            copyStyle(from, copy, store.getWorkspace(), undo);
            List<String> warnings = new ArrayList<>();
            if (old == null) {
                publish(copy, undo);
            } else {
                String replaced = ownTable((FeatureTypeInfo) old.getResource());
                replace(old, copy, type, undo);
                copy = old;
                emptyTiles(old, warnings);
                if (replaced != null) dropReplaced(replaced, target, warnings);
            }
            Map<String, Object> out = Views.published(copy, old == null, warnings);
            out.put("features", features);
            return out;
        } catch (IOException | RuntimeException e) {
            String failed = step;
            LOG.log(Level.WARNING, e, () -> "gs_copy_layer failed while " + failed + " for " + from.prefixedName());
            boolean clean = undo.run();
            // A JDBC store can keep a wrong map of column types after a table it could not make, and then fails for every later table.
            if (failed.equals(CREATING)) catalog.getResourcePool().clear(store);
            String left = clean ? "nothing changed" : "not everything could be undone, ask an administrator to check the target layer";
            throw new ToolException(COPY_FAILED + "failed while " + failed + "; " + left);
        } catch (Error e) {
            undo.run();
            throw e;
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
        Catalog all = everything();
        if (all.getResourceByName(ws.getName(), name, ResourceInfo.class) != null || all.getLayerByName(ws.getName() + ":" + name) != null
                || all.getLayerGroupByName(ws.getName(), name) != null) {
            throw new ToolException(NAME_TAKEN + "the target workspace has another layer of this name");
        }
        return null;
    }

    /** The catalog without the caller's rules. Only for yes or no questions; the answer never names what the caller cannot see. */
    private Catalog everything() {
        return GeoServerExtensions.bean("rawCatalog") instanceof Catalog raw ? raw : catalog;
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

    private static SimpleFeatureType tableType(LayerInfo from, SimpleFeatureType schema, List<String> tables) {
        SimpleFeatureTypeBuilder builder = new SimpleFeatureTypeBuilder();
        String table;
        do table = stem(from.getName()) + "_" + stamp();
        while (tables.contains(table));
        builder.setName(table);
        for (AttributeDescriptor d : schema.getAttributeDescriptors()) {
            Class<?> binding = d.getType().getBinding();
            if (d instanceof GeometryDescriptor g) {
                Object dimension = g.getUserData().get(Hints.COORDINATE_DIMENSION);
                if (dimension != null) builder.userData(Hints.COORDINATE_DIMENSION, dimension);
                builder.add(g.getLocalName(), binding,
                        g.getCoordinateReferenceSystem() == null ? ((FeatureTypeInfo) from.getResource()).getCRS() : g.getCoordinateReferenceSystem());
            } else {
                builder.add(d.getLocalName(), columnType(binding));
            }
        }
        builder.setDefaultGeometry(schema.getGeometryDescriptor().getLocalName());
        return builder.buildFeatureType();
    }

    static Class<?> columnType(Class<?> type) {
        return PLAIN_TYPES.contains(type) ? type : String.class;
    }

    static Object columnValue(Object value, Class<?> type) {
        if (value == null || type != String.class) return value;
        return value instanceof Object[] list ? Arrays.deepToString(list) : value.toString();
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
                    for (AttributeDescriptor d : type.getAttributeDescriptors()) {
                        row.setAttribute(d.getLocalName(), columnValue(feature.getAttribute(d.getLocalName()), d.getType().getBinding()));
                    }
                    to.write();
                    count++;
                }
            } catch (IOException | RuntimeException | Error e) {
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
            ft.getMetadata().put(TABLE_MARK, table);
            LayerInfo layer = builder.buildLayer(ft);
            layer.setAttribution(from.getAttribution());
            return layer;
        } catch (IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    /** Refuses before anything is made when the name of the private style belongs to a style of someone else. */
    private void checkStyle(LayerInfo from, WorkspaceInfo ws) {
        StyleInfo source = from.getDefaultStyle();
        if (source == null || source.getWorkspace() == null) return;
        StyleInfo style = catalog.getStyleByName(ws, STYLE_PREFIX + from.getName());
        if (style != null && !from.getName().equals(style.getMetadata().get(STYLE_MARK, String.class))) {
            throw new ToolException(NAME_TAKEN + "the target workspace has another style named '" + style.getName() + "'");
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
            made.getMetadata().put(STYLE_MARK, name.substring(STYLE_PREFIX.length()));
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

    private void publish(LayerInfo layer, Undo undo) {
        FeatureTypeInfo ft = (FeatureTypeInfo) layer.getResource();
        undo.add(() -> {
            if (ft.getId() != null && catalog.getFeatureType(ft.getId()) != null) catalog.remove(ft);
        });
        catalog.add(ft);
        undo.add(() -> {
            if (layer.getId() != null && catalog.getLayer(layer.getId()) != null) catalog.remove(layer);
        });
        catalog.add(layer);
    }

    // In place: removing a layer also removes its access rules, and leaves a moment without the layer.
    private void replace(LayerInfo old, LayerInfo copy, SimpleFeatureType table, Undo undo) {
        FeatureTypeInfo type = (FeatureTypeInfo) old.getResource();
        FeatureTypeInfo typeBefore = catalog.getFactory().createFeatureType();
        assign(typeBefore, type);
        List<AttributeTypeInfo> columnsBefore = List.copyOf(type.getAttributes());
        LayerInfo before = catalog.getFactory().createLayer();
        assign(before, old);
        undo.add(() -> emptyTiles(old, new ArrayList<>()));
        undo.add(() -> {
            FeatureTypeInfo now = catalog.getFeatureType(type.getId());
            assign(now, typeBefore);
            now.getAttributes().clear();
            now.getAttributes().addAll(columnsBefore);
            catalog.save(now);
        });
        keepColumns(type, table);
        assign(type, (FeatureTypeInfo) copy.getResource());
        catalog.save(type);
        undo.add(() -> {
            LayerInfo now = catalog.getLayer(old.getId());
            assign(now, before);
            catalog.save(now);
        });
        assign(old, copy);
        catalog.save(old);
    }

    // The columns an administrator chose to show. One that left the source must go, the catalog refuses it; an empty list would show every column.
    private static void keepColumns(FeatureTypeInfo type, SimpleFeatureType table) {
        if (type.getAttributes().isEmpty()) return;
        type.getAttributes().removeIf(column -> {
            try {
                String source = column.getSource() == null ? "\"" + column.getName() + "\"" : column.getSource();
                return Arrays.stream(DataUtilities.attributeNames(ECQL.toExpression(source))).anyMatch(name -> table.getDescriptor(name) == null);
            } catch (CQLException e) {
                throw new IllegalStateException(e);
            }
        });
        if (type.getAttributes().isEmpty()) throw new IllegalStateException("none of the columns chosen for " + type.prefixedName() + " is left");
    }

    /** What a copy sets on a feature type; everything else an administrator set on the target stays. */
    private static void assign(FeatureTypeInfo to, FeatureTypeInfo from) {
        to.setNativeName(from.getNativeName());
        to.setTitle(from.getTitle());
        to.setAbstract(from.getAbstract());
        to.getKeywords().clear();
        to.getKeywords().addAll(from.getKeywords());
        to.setNativeCRS(from.getNativeCRS());
        to.setSRS(from.getSRS());
        to.setProjectionPolicy(from.getProjectionPolicy());
        to.setNativeBoundingBox(from.getNativeBoundingBox());
        to.setLatLonBoundingBox(from.getLatLonBoundingBox());
        String mark = from.getMetadata().get(TABLE_MARK, String.class);
        if (mark == null) to.getMetadata().remove(TABLE_MARK);
        else to.getMetadata().put(TABLE_MARK, mark);
    }

    private static void assign(LayerInfo to, LayerInfo from) {
        to.setAttribution(from.getAttribution());
        to.setDefaultStyle(from.getDefaultStyle());
        to.getStyles().clear();
        to.getStyles().addAll(from.getStyles());
    }

    /**
     * GeoWebCache does not notice that a layer shows another table. It is not a dependency and some deployments run without it, so it is called by the name
     * of its bean.
     */
    private void emptyTiles(LayerInfo layer, List<String> warnings) {
        Object cache;
        try {
            cache = GeoServerExtensions.bean("gwcFacade");
        } catch (NoSuchBeanDefinitionException e) {
            return;
        }
        try {
            Method truncate = cache.getClass().getMethod("truncate", String.class);
            truncate.invoke(cache, layer.prefixedName());
            for (LayerGroupInfo group : everything().getLayerGroups()) {
                if (new LayerGroupHelper(group).allLayers().stream().anyMatch(l -> l != null && layer.getId().equals(l.getId()))) truncate.invoke(cache, group.prefixedName());
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "gs_copy_layer cannot empty the tile cache of " + layer.prefixedName());
            warnings.add("Old tiles of '" + layer.prefixedName() + "' may still be shown until they expire");
        }
    }

    /** The table of the layer when an earlier copy made it, or null. */
    private static String ownTable(FeatureTypeInfo ft) {
        String table = ft.getMetadata().get(TABLE_MARK, String.class);
        return ft.getNativeName().equals(table) ? table : null;
    }

    /** The new table is out by now, so a failure is a warning. The warning does not say why: the caller may not see the other layer. */
    private void dropReplaced(String table, DataStore target, List<String> warnings) {
        try {
            if (!isUsed(table)) {
                dropTable(target, table);
                return;
            }
            LOG.log(Level.INFO, () -> "gs_copy_layer keeps the table " + table + ", another layer uses it");
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "gs_copy_layer cannot remove the replaced table " + table);
        }
        warnings.add("The replaced table '" + table + "' was not removed");
    }

    // The stamp makes the name unique, so any layer that names the table is taken as a user of it, whatever its store is called or points to.
    private boolean isUsed(String table) {
        return everything().getFeatureTypes().stream().anyMatch(ft -> table.equalsIgnoreCase(ft.getNativeName())
                || ft.getMetadata().get(FeatureTypeInfo.JDBC_VIRTUAL_TABLE) instanceof VirtualTable view && view.getSql().contains(table));
    }

    private static void dropTable(DataStore target, String table) throws IOException {
        if (Arrays.asList(target.getTypeNames()).contains(table)) target.removeSchema(table);
    }
}
