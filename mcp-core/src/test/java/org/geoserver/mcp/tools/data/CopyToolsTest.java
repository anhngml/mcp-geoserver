package org.geoserver.mcp.tools.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.geoserver.catalog.AttributeTypeInfo;
import org.geoserver.catalog.Catalog;
import org.geoserver.catalog.CatalogInfo;
import org.geoserver.catalog.DataStoreInfo;
import org.geoserver.catalog.DimensionInfo;
import org.geoserver.catalog.FeatureTypeInfo;
import org.geoserver.catalog.Keyword;
import org.geoserver.catalog.LayerGroupInfo;
import org.geoserver.catalog.LayerInfo;
import org.geoserver.catalog.ResourceInfo;
import org.geoserver.catalog.StoreInfo;
import org.geoserver.catalog.StyleInfo;
import org.geoserver.catalog.WorkspaceInfo;
import org.geoserver.catalog.event.AbstractCatalogListener;
import org.geoserver.catalog.event.CatalogRemoveEvent;
import org.geoserver.mcp.McpToolTestSupport;
import org.geoserver.mcp.tool.ToolException;
import org.geoserver.mcp.tools.catalog.LayerTools;
import org.geoserver.platform.GeoServerExtensions;
import org.geoserver.security.AccessMode;
import org.geoserver.security.impl.DataAccessRule;
import org.geoserver.security.impl.DataAccessRuleDAO;
import org.geotools.api.data.DataStore;
import org.geotools.api.data.SimpleFeatureStore;
import org.geotools.api.data.Transaction;
import org.geotools.api.feature.simple.SimpleFeature;
import org.geotools.api.feature.simple.SimpleFeatureType;
import org.geoserver.catalog.impl.DimensionInfoImpl;
import org.geotools.api.filter.Filter;
import org.geotools.data.collection.ListFeatureCollection;
import org.geotools.data.simple.SimpleFeatureIterator;
import org.geotools.feature.simple.SimpleFeatureBuilder;
import org.geotools.feature.simple.SimpleFeatureTypeBuilder;
import org.geotools.geometry.jts.ReferencedEnvelope;
import org.geotools.referencing.CRS;
import org.junit.Before;
import org.junit.Test;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Point;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

/** With the environment variable COPY_TEST_POSTGIS (a host with an empty database gis, user gis, password x), the stores are PostGIS schemas. */
public class CopyToolsTest extends McpToolTestSupport {
    static final String POSTGIS = System.getenv("COPY_TEST_POSTGIS");
    static final String FROM = "cite";
    static final String TO = "sf";
    static final String DRAFTS = "copy_drafts";
    static final String PUBLIC = "copy_public";
    static final String OTHER = "copy_other";
    static final String SECRET = "jdbc:postgresql://db.internal/x INSERT INTO";
    static final String SLD = "<StyledLayerDescriptor version=\"1.0.0\" xmlns=\"http://www.opengis.net/sld\"><NamedLayer><Name>x</Name><UserStyle><FeatureTypeStyle><Rule>"
            + "<PointSymbolizer><Graphic><Size>%d</Size></Graphic></PointSymbolizer></Rule></FeatureTypeStyle></UserStyle></NamedLayer></StyledLayerDescriptor>";

    @Before
    public void stores() throws Exception {
        login("admin", "geoserver", "ROLE_ADMINISTRATOR");
        store(FROM, DRAFTS);
        store(TO, PUBLIC);
        store(TO, OTHER);
    }

    void store(String ws, String name) throws Exception {
        store(ws, name, name);
    }

    void store(String ws, String name, String place) throws Exception {
        Catalog c = getCatalog();
        if (c.getDataStoreByName(ws, name) != null) return;
        DataStoreInfo ds = c.getFactory().createDataStore();
        ds.setName(name);
        ds.setWorkspace(c.getWorkspaceByName(ws));
        ds.setEnabled(true);
        if (POSTGIS != null) {
            ds.setType("PostGIS");
            ds.getConnectionParameters().putAll(Map.of("dbtype", "postgis", "host", POSTGIS, "port", "5432", "database", "gis", "user", "gis", "passwd", "x", "schema", place));
            if (place.equals(name)) sql("DROP SCHEMA IF EXISTS " + place + " CASCADE; CREATE SCHEMA " + place);
        } else {
            ds.setType("GeoPackage");
            ds.getConnectionParameters().put("dbtype", "geopkg");
            ds.getConnectionParameters().put("database", new File(getTestData().getDataDirectoryRoot(), place + ".gpkg").toURI().toString());
            ds.getConnectionParameters().put("read_only", false);
        }
        c.add(ds);
    }

    void sql(String sql) throws Exception {
        try (var c = java.sql.DriverManager.getConnection("jdbc:postgresql://" + POSTGIS + "/gis", "gis", "x"); var st = c.createStatement()) {
            st.execute(sql);
        }
    }

    DataStore raw(String ws, String store) throws IOException {
        return (DataStore) getCatalog().getDataStoreByName(ws, store).getDataStore(null);
    }

    List<String> tables(String store, String name) throws IOException {
        return Arrays.stream(raw(TO, store).getTypeNames()).filter(t -> t.startsWith(name + "_")).sorted().toList();
    }

    void draft(String name, int count, String... columns) throws Exception {
        draft(FROM, DRAFTS, name, count, columns);
    }

    void draft(String ws, String store, String name, int count, String... columns) throws Exception {
        List<String> features = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            StringBuilder properties = new StringBuilder("\"n\":" + i);
            for (String c : columns) properties.append(",\"").append(c).append("\":\"").append(c).append(i).append('"');
            features.add(GeoJsonTableTest.feature("{\"type\":\"Point\",\"coordinates\":[" + (109 + i / 1000.0) + ",12.5]}", "{" + properties + "}"));
        }
        Map<String, Object> args = new HashMap<>(Map.of("workspace", ws, "store", store, "name", name,
                "geojson", GeoJsonTableTest.read(GeoJsonTableTest.collection(features.toArray(String[]::new))), "title", "Title of " + name, "abstract", "About " + name));
        args.put("keywords", List.of("kind:one", "two"));
        run(tool(new ImportTools(getCatalog(), new LayerTools(getCatalog())).tools(), "gs_import_features"), args);
    }

    StyleInfo style(String ws, String name, int size) throws IOException {
        Catalog c = getCatalog();
        StyleInfo s = c.getFactory().createStyle();
        s.setName(name);
        s.setWorkspace(ws == null ? null : c.getWorkspaceByName(ws));
        s.setFilename(name + ".sld");
        c.getResourcePool().writeStyle(s, new ByteArrayInputStream(SLD.formatted(size).getBytes(StandardCharsets.UTF_8)));
        c.add(s);
        return c.getStyleByName(s.getWorkspace(), name);
    }

    String body(StyleInfo s) throws IOException {
        try (var r = getCatalog().getResourcePool().readStyle(s)) {
            return String.join("\n", r.lines().toList());
        }
    }

    void setStyle(String layer, StyleInfo s) {
        LayerInfo l = getCatalog().getLayerByName(layer);
        l.setDefaultStyle(s);
        getCatalog().save(l);
    }

    JsonNode copy(String name) throws Exception {
        return copy(getCatalog(), name);
    }

    JsonNode copy(Catalog catalog, String name) throws Exception {
        return run(tool(new CopyTools(catalog).tools(), "gs_copy_layer"), Map.of("layer", FROM + ":" + name, "workspace", TO, "store", PUBLIC));
    }

    String refused(Catalog catalog, String layer, String ws, String store) {
        String message = assertThrows(ToolException.class, () -> run(tool(new CopyTools(catalog).tools(), "gs_copy_layer"),
                Map.of("layer", layer, "workspace", ws, "store", store))).getMessage();
        assertFalse(message, message.contains("\n") || message.contains("internal") || message.contains("INSERT"));
        return message;
    }

    void assertRefused(String code, String layer, String ws, String store) {
        String message = refused(getCatalog(), layer, ws, store);
        assertTrue(message, message.startsWith(code + ": "));
    }

    List<Object> values(String layer, String attribute) throws IOException {
        List<Object> out = new ArrayList<>();
        FeatureTypeInfo ft = (FeatureTypeInfo) getCatalog().getLayerByName(layer).getResource();
        try (SimpleFeatureIterator it = (SimpleFeatureIterator) ft.getFeatureSource(null, null).getFeatures().features()) {
            while (it.hasNext()) out.add(it.next().getAttribute(attribute));
        }
        return out;
    }

    @Test
    public void copiesLayer() throws Exception {
        draft("points", 200, "label");
        LayerInfo source = getCatalog().getLayerByName("cite:points");
        source.setDefaultStyle(style(FROM, "points_style", 7));
        source.getStyles().add(getCatalog().getStyleByName("line"));
        source.getStyles().add(getCatalog().getStyleByName(getCatalog().getWorkspaceByName(FROM), "points_style"));
        source.setAttribution(getCatalog().getFactory().createAttribution());
        source.getAttribution().setTitle("Somebody");
        getCatalog().save(source);
        FeatureTypeInfo ft = getCatalog().getFeatureTypeByName(FROM, "points");
        Keyword word = new Keyword("three");
        word.setVocabulary("v");
        ft.getKeywords().add(word);
        getCatalog().save(ft);

        JsonNode r = copy("points");
        assertEquals("sf:points", r.get("name").asText());
        assertEquals("sf:copy_public", r.get("store").asText());
        assertEquals(200, r.get("features").asInt());
        assertTrue(r.get("created").asBoolean());
        assertNull(r.get("warnings"));
        assertTrue(r.get("nativeName").asText(), r.get("nativeName").asText().matches("points_\\d{13}"));

        LayerInfo copy = getCatalog().getLayerByName("sf:points");
        FeatureTypeInfo made = (FeatureTypeInfo) copy.getResource();
        assertEquals("Title of points", made.getTitle());
        assertEquals("About points", made.getAbstract());
        ft = getCatalog().getFeatureTypeByName(FROM, "points");
        assertEquals(ft.getKeywords(), made.getKeywords());
        assertEquals("EPSG:4326", made.getSRS());
        assertEquals(ft.getNativeBoundingBox(), made.getNativeBoundingBox());
        assertEquals("Somebody", copy.getAttribution().getTitle());
        assertEquals("sf:published_points", copy.getDefaultStyle().prefixedName());
        assertEquals(body(source.getDefaultStyle()), body(copy.getDefaultStyle()));
        assertEquals(List.of("line"), copy.getStyles().stream().map(StyleInfo::prefixedName).toList());
        assertEquals(values("cite:points", "n"), values("sf:points", "n"));
        assertEquals(values("cite:points", "label"), values("sf:points", "label"));
        assertEquals(values("cite:points", "geom").toString(), values("sf:points", "geom").toString());
    }

    @Test
    public void keepsAGlobalStyle() throws Exception {
        draft("plain", 1);
        setStyle("cite:plain", getCatalog().getStyleByName("line"));
        assertEquals("line", copy("plain").get("defaultStyle").asText());
        assertNull(getCatalog().getStyleByName(getCatalog().getWorkspaceByName(TO), "published_plain"));
    }

    @Test
    public void anEmptiedLayerKeepsItsBounds() throws Exception {
        draft("emptied", 3);
        ((SimpleFeatureStore) raw(FROM, DRAFTS).getFeatureSource("emptied")).removeFeatures(Filter.INCLUDE);
        assertEquals(0, copy("emptied").get("features").asInt());
        ReferencedEnvelope bounds = getCatalog().getFeatureTypeByName(TO, "emptied").getNativeBoundingBox();
        assertEquals(109.002, bounds.getMaxX(), 1e-3);
        assertEquals(getCatalog().getFeatureTypeByName(FROM, "emptied").getNativeBoundingBox(), bounds);
    }

    @Test
    public void copyIsIndependent() throws Exception {
        draft("frozen", 3);
        setStyle("cite:frozen", style(FROM, "frozen_style", 7));
        copy("frozen");
        SimpleFeatureStore writer = (SimpleFeatureStore) raw(FROM, DRAFTS).getFeatureSource("frozen");
        writer.modifyFeatures("n", 99L, Filter.INCLUDE);
        assertEquals("[0, 1, 2]", values("sf:frozen", "n").toString());
        writer.removeFeatures(Filter.INCLUDE);
        getCatalog().getResourcePool().writeStyle(getCatalog().getStyleByName(getCatalog().getWorkspaceByName(FROM), "frozen_style"),
                new ByteArrayInputStream(SLD.formatted(20).getBytes(StandardCharsets.UTF_8)));
        assertEquals("[0, 1, 2]", values("sf:frozen", "n").toString());
        assertTrue(body(getCatalog().getLayerByName("sf:frozen").getDefaultStyle()).contains("<Size>7<"));
        remove("cite:frozen");
        assertEquals("[0, 1, 2]", values("sf:frozen", "n").toString());
    }

    void remove(String layer) throws IOException {
        LayerInfo l = getCatalog().getLayerByName(layer);
        FeatureTypeInfo ft = (FeatureTypeInfo) l.getResource();
        getCatalog().remove(l);
        getCatalog().remove(ft);
        ((DataStore) ft.getStore().getDataStore(null)).removeSchema(ft.getNativeName());
    }

    @Test
    public void replacesOwnCopy() throws Exception {
        draft("again", 2, "before");
        setStyle("cite:again", style(FROM, "again_style", 7));
        copy("again");
        String first = tables(PUBLIC, "again").get(0);
        remove("cite:again");
        draft("again", 5, "after");
        setStyle("cite:again", getCatalog().getStyleByName(getCatalog().getWorkspaceByName(FROM), "again_style"));
        getCatalog().getResourcePool().writeStyle(getCatalog().getStyleByName(getCatalog().getWorkspaceByName(FROM), "again_style"),
                new ByteArrayInputStream(SLD.formatted(21).getBytes(StandardCharsets.UTF_8)));

        JsonNode r = copy("again");
        assertFalse(r.get("created").asBoolean());
        assertNull(r.get("warnings"));
        assertEquals("[after0, after1, after2, after3, after4]", values("sf:again", "after").toString());
        SimpleFeatureType schema = (SimpleFeatureType) getCatalog().getFeatureTypeByName(TO, "again").getFeatureType();
        assertNull(schema.getDescriptor("before"));
        assertTrue(body(getCatalog().getLayerByName("sf:again").getDefaultStyle()).contains("<Size>21<"));
        assertEquals(List.of(r.get("nativeName").asText()), tables(PUBLIC, "again"));
        assertNotEquals(first, r.get("nativeName").asText());
    }

    @Test
    public void refuses() throws Exception {
        draft("wanted", 1);
        draft(TO, OTHER, "wanted", 2);
        assertRefused("name_taken", "cite:wanted", TO, PUBLIC);
        assertEquals("sf:copy_other", getCatalog().getLayerByName("sf:wanted").getResource().getStore().getWorkspace().getName() + ":"
                + getCatalog().getLayerByName("sf:wanted").getResource().getStore().getName());
        assertRefused("name_taken", "cite:wanted", FROM, DRAFTS);
        assertEquals(1, values("cite:wanted", "n").size());

        draft("grouped", 1);
        group("grouped", "sf:wanted");
        assertRefused("name_taken", "cite:grouped", TO, PUBLIC);

        assertRefused("not_vector", "wcs:BlueMarble", TO, PUBLIC);
        assertRefused("not_vector", "cite:Geometryless", TO, PUBLIC);
        for (String layer : List.of("cite:nope", "nope:wanted", "wanted", "cite:", ":wanted", "a:b:c", "cite:wanted\n")) assertRefused("not_found", layer, TO, PUBLIC);
        assertRefused("not_found", "cite:wanted", TO, "nope");
        assertRefused("not_found", "cite:wanted", "nope", PUBLIC);
        assertRefused("not_writable", "cite:wanted", "wcs", "BlueMarble");

        LayerInfo off = getCatalog().getLayerByName("cite:grouped");
        off.setEnabled(false);
        getCatalog().save(off);
        assertRefused("not_found", "cite:grouped", TO, PUBLIC);
        for (String name : List.of("wanted", "grouped", "BlueMarble", "Geometryless")) assertEquals(List.of(), tables(PUBLIC, name));
    }

    @Test
    public void followsTheRulesOfTheCaller() throws Exception {
        draft("ruled", 1);
        draft("hidden", 1);
        draft("guarded", 1);
        String guarded = copy("guarded").get("nativeName").asText();
        addLayerAccessRule(FROM, "*", AccessMode.READ, "ROLE_COPIER", "ROLE_READER");
        addLayerAccessRule(FROM, "*", AccessMode.WRITE, "ROLE_OTHER");
        addLayerAccessRule(FROM, "hidden", AccessMode.READ, "ROLE_OTHER");
        addLayerAccessRule(TO, "*", AccessMode.READ, "*");
        addLayerAccessRule(TO, "*", AccessMode.WRITE, "ROLE_COPIER");
        addLayerAccessRule(TO, "guarded", AccessMode.WRITE, "ROLE_OTHER");
        try {
            login("reader", "x", "ROLE_READER");
            assertRefused("not_writable", "cite:ruled", TO, PUBLIC);
            login("copier", "x", "ROLE_COPIER");
            assertEquals("not_writable: you cannot replace the layer of this name", refused(getCatalog(), "cite:guarded", TO, PUBLIC));
            assertRefused("not_found", "cite:hidden", TO, PUBLIC);
            assertRefused("not_writable", "cite:ruled", FROM, DRAFTS);
            assertTrue(copy("ruled").get("created").asBoolean());
            assertFalse(copy("ruled").get("created").asBoolean());
            assertEquals("copy_failed: failed while publishing the layer; nothing changed", refused(failing(LayerInfo.class, false), "cite:ruled", TO, PUBLIC));
        } finally {
            dropRules(FROM, TO);
        }
        assertEquals(List.of(), tables(PUBLIC, "hidden"));
        assertEquals(List.of(guarded), tables(PUBLIC, "guarded"));
        assertEquals(1, tables(PUBLIC, "ruled").size());
        assertEquals("[0]", values("sf:ruled", "n").toString());
    }

    interface Break {
        void apply(DataStore store) throws Exception;
    }

    Catalog broken(Break rule) throws Exception {
        DataStore target = spy(raw(TO, PUBLIC));
        rule.apply(target);
        DataStoreInfo info = spy(getCatalog().getDataStoreByName(TO, PUBLIC));
        doReturn(target).when(info).getDataStore(any());
        Catalog catalog = spy(getCatalog());
        doReturn(info).when(catalog).getStoreByName(any(WorkspaceInfo.class), eq(PUBLIC), eq(StoreInfo.class));
        return catalog;
    }

    /** Runs a copy that breaks, over an older copy and over nothing: the target must look as before. */
    void assertKeeps(Catalog catalog, String says) throws Exception {
        LayerInfo before = getCatalog().getLayerByName("sf:kept");
        List<String> tables = tables(PUBLIC, "kept");
        assertEquals("copy_failed: failed while " + says + "; nothing changed", refused(catalog, "cite:kept", TO, PUBLIC));
        LayerInfo after = getCatalog().getLayerByName("sf:kept");
        assertNotNull(after);
        assertEquals(before.getId(), after.getId());
        assertEquals("Title of kept", after.getResource().getTitle());
        assertEquals("[0, 1]", values("sf:kept", "n").toString());
        assertEquals("sf:published_kept", after.getDefaultStyle().prefixedName());
        assertTrue(body(after.getDefaultStyle()).contains("<Size>7<"));
        assertEquals(tables, tables(PUBLIC, "kept"));
        assertEquals("copy_failed: failed while " + says + "; nothing changed", refused(catalog, "cite:unborn", TO, PUBLIC));
        assertNull(getCatalog().getLayerByName("sf:unborn"));
        assertNull(getCatalog().getFeatureTypeByName(TO, "unborn"));
        assertNull(getCatalog().getStyleByName(getCatalog().getWorkspaceByName(TO), "published_unborn"));
        assertEquals(List.of(), Arrays.stream(new File(getTestData().getDataDirectoryRoot(), "workspaces/sf/styles").list()).filter(f -> f.startsWith("published_unborn")).toList());
        assertEquals(List.of(), tables(PUBLIC, "unborn"));
    }

    @Test
    public void failureKeepsOldCopy() throws Exception {
        draft("kept", 2);
        draft("unborn", 2);
        StyleInfo style = style(FROM, "kept_style", 7);
        setStyle("cite:kept", style);
        setStyle("cite:unborn", style);
        copy("kept");
        getCatalog().getResourcePool().writeStyle(style, new ByteArrayInputStream(SLD.formatted(30).getBytes(StandardCharsets.UTF_8)));

        assertKeeps(broken(store -> doThrow(new IOException(SECRET)).when(store).createSchema(any())), "creating the table");
        assertKeeps(broken(store -> doAnswer(call -> {
            call.callRealMethod();
            throw new IOException(SECRET);
        }).when(store).createSchema(any())), "creating the table");
        AtomicInteger writes = new AtomicInteger();
        assertKeeps(broken(store -> doAnswer(call -> {
            var writer = spy((org.geotools.api.data.FeatureWriter<?, ?>) call.callRealMethod());
            doAnswer(write -> {
                if (writes.incrementAndGet() % 2 == 0) throw new IOException(SECRET);
                return write.callRealMethod();
            }).when(writer).write();
            return writer;
        }).when(store).getFeatureWriterAppend(anyString(), any(Transaction.class))), "copying the features");

        assertFalse(copy("kept").get("created").asBoolean());
        assertTrue(body(getCatalog().getLayerByName("sf:kept").getDefaultStyle()).contains("<Size>30<"));
        assertEquals(1, tables(PUBLIC, "kept").size());
    }

    @Test
    public void saysWhenSomethingIsLeft() throws Exception {
        draft("stuck", 1);
        Catalog stuck = broken(store -> {
            doThrow(new IOException(SECRET)).when(store).getFeatureWriterAppend(anyString(), any(Transaction.class));
            doThrow(new IOException(SECRET)).when(store).removeSchema(anyString());
        });
        assertTrue(refused(stuck, "cite:stuck", TO, PUBLIC).contains("not everything could be undone"));

        draft("heavy", 1);
        copy("heavy");
        JsonNode r = copy(broken(store -> doThrow(new IOException(SECRET)).when(store).removeSchema(anyString())), "heavy");
        assertTrue(r.get("warnings").get(0).asText(), r.get("warnings").get(0).asText().matches("The replaced table 'heavy_\\d{13}' was not removed"));
        assertEquals(2, tables(PUBLIC, "heavy").size());
    }

    @Test
    public void keepsATableItDidNotMake() throws Exception {
        draft("handmade", 3);
        draft(TO, PUBLIC, "handmade", 1);
        Map<?, ?> before = getCatalog().getFeatureTypeByName(TO, "handmade").getMetadata();
        assertTrue(refused(failing(LayerInfo.class, true), "cite:handmade", TO, PUBLIC).endsWith("; nothing changed"));
        assertEquals(before, getCatalog().getFeatureTypeByName(TO, "handmade").getMetadata());
        assertEquals(1, values("sf:handmade", "n").size());
        assertFalse(copy("handmade").get("created").asBoolean());
        assertTrue(Arrays.asList(raw(TO, PUBLIC).getTypeNames()).contains("handmade"));
        assertEquals(3, values("sf:handmade", "n").size());
    }

    @Test
    public void keepsATableAnotherLayerShows() throws Exception {
        draft("shared", 1);
        String table = copy("shared").get("nativeName").asText();
        run(tool(new LayerTools(getCatalog()).tools(), "gs_publish_layer"),
                Map.of("workspace", TO, "store", PUBLIC, "nativeName", table, "name", "second_view"));
        copy("shared");
        assertTrue(tables(PUBLIC, "shared").contains(table));
        assertEquals(1, values("sf:second_view", "n").size());
    }

    void group(String name, String member) throws Exception {
        LayerGroupInfo group = getCatalog().getFactory().createLayerGroup();
        group.setName(name);
        group.setWorkspace(getCatalog().getWorkspaceByName(TO));
        group.getLayers().add(getCatalog().getLayerByName(member));
        group.getStyles().add(null);
        group.setBounds(new ReferencedEnvelope(0, 1, 0, 1, CRS.decode("EPSG:4326")));
        getCatalog().add(group);
    }

    void dropRules(String... roots) throws Exception {
        login("admin", "geoserver", "ROLE_ADMINISTRATOR");
        DataAccessRuleDAO rules = DataAccessRuleDAO.get();
        for (DataAccessRule rule : List.copyOf(rules.getRules())) if (List.of(roots).contains(rule.getRoot())) rules.removeRule(rule);
        rules.storeRules();
    }

    @Test
    public void aSecondCopyChangesTheLayerInPlace() throws Exception {
        assertNotNull(GeoServerExtensions.bean("securedResourceNameChangeListener"));
        draft("placed", 1, "before");
        copy("placed");
        group("holder", "sf:placed");
        LayerInfo old = getCatalog().getLayerByName("sf:placed");
        old.setEnabled(false);
        old.setAdvertised(false);
        getCatalog().save(old);
        FeatureTypeInfo oldType = getCatalog().getFeatureTypeByName(TO, "placed");
        oldType.setMaxFeatures(7);
        getCatalog().save(oldType);
        addLayerAccessRule(TO, "placed", AccessMode.READ, "ROLE_CHOSEN");
        remove("cite:placed");
        draft("placed", 3, "after");
        CatalogRemovals removals = new CatalogRemovals();
        getCatalog().addListener(removals);
        try {
            assertFalse(copy("placed").get("created").asBoolean());
            assertTrue(DataAccessRuleDAO.get().getRules().stream().anyMatch(rule -> "placed".equals(rule.getLayer()) && rule.getRoles().contains("ROLE_CHOSEN")));
        } finally {
            getCatalog().removeListener(removals);
            dropRules(TO);
        }
        assertEquals(List.of(), removals.seen);
        LayerInfo now = getCatalog().getLayerByName("sf:placed");
        FeatureTypeInfo type = (FeatureTypeInfo) now.getResource();
        assertEquals(List.of(old.getId(), oldType.getId()), List.of(now.getId(), type.getId()));
        assertFalse(now.isEnabled() || now.isAdvertised());
        assertEquals(7, type.getMaxFeatures());
        assertEquals("[after0, after1, after2]", values("sf:placed", "after").toString());
        assertNull(((SimpleFeatureType) type.getFeatureType()).getDescriptor("before"));
        assertEquals(109.002, type.getNativeBoundingBox().getMaxX(), 1e-3);
        assertEquals(109.002, type.getLatLonBoundingBox().getMaxX(), 1e-3);
        assertEquals("sf:placed", getCatalog().getLayerGroupByName(getCatalog().getWorkspaceByName(TO), "holder").getLayers().get(0).prefixedName());
        assertEquals(1, tables(PUBLIC, "placed").size());
    }

    @Test
    public void aSecondCopyTakesTheNewTextsAndStyles() throws Exception {
        draft("retold", 1);
        setStyle("cite:retold", style(FROM, "retold_style", 7));
        copy("retold");
        LayerInfo source = getCatalog().getLayerByName("cite:retold");
        source.setDefaultStyle(getCatalog().getStyleByName("line"));
        source.getStyles().add(getCatalog().getStyleByName("polygon"));
        source.setAttribution(getCatalog().getFactory().createAttribution());
        source.getAttribution().setTitle("Somebody");
        getCatalog().save(source);
        FeatureTypeInfo type = getCatalog().getFeatureTypeByName(FROM, "retold");
        type.setTitle("New title");
        type.setAbstract("New text");
        type.setSRS("EPSG:4258");
        type.getKeywords().clear();
        type.getKeywords().add(new Keyword("new"));
        getCatalog().save(type);

        assertEquals("copy_failed: failed while publishing the layer; nothing changed", refused(failing(LayerInfo.class, true), "cite:retold", TO, PUBLIC));
        assertRetold("sf:published_retold", List.of(), null, "Title of retold", "About retold", "EPSG:4326", 4);
        assertFalse(copy("retold").get("created").asBoolean());
        assertRetold("line", List.of("polygon"), "Somebody", "New title", "New text", "EPSG:4258", 1);
    }

    void assertRetold(String style, List<String> more, String attribution, String title, String text, String srs, int keywords) {
        LayerInfo layer = getCatalog().getLayerByName("sf:retold");
        assertEquals(style, layer.getDefaultStyle().prefixedName());
        assertEquals(more, layer.getStyles().stream().map(StyleInfo::prefixedName).toList());
        assertEquals(attribution, layer.getAttribution() == null ? null : layer.getAttribution().getTitle());
        assertEquals(List.of(title, text, srs), List.of(layer.getResource().getTitle(), layer.getResource().getAbstract(), layer.getResource().getSRS()));
        assertEquals(keywords, layer.getResource().getKeywords().size());
    }

    @Test
    public void aSecondCopyKeepsAChosenListOfColumns() throws Exception {
        draft("chosen", 1);
        copy("chosen");
        List<String> all = columns("chosen", TO);
        List<String> less = all.stream().filter(c -> !c.equals("n")).toList();
        choose("chosen", TO, less);
        assertFalse(copy("chosen").get("created").asBoolean());
        assertEquals(less, columns("chosen", TO));

        choose("chosen", TO, all);
        choose("chosen", FROM, less);
        assertMismatch("chosen", "the chosen columns of the target layer use 'n', which the source no longer has");
        choose("chosen", TO, List.of("n"));
        choose("chosen", FROM, all);
        assertMismatch("chosen", "the chosen columns of the target layer have no geometry");
        assertEquals(List.of("n"), columns("chosen", TO));
    }

    /** Refused with nothing changed: same layer, settings and rows, no new table. */
    void assertMismatch(String name, String why) throws Exception {
        LayerInfo layer = getCatalog().getLayerByName("sf:" + name);
        List<String> tables = tables(PUBLIC, name);
        String before = layer.getResource().getNativeName() + layer.getResource().getMetadata() + ((FeatureTypeInfo) layer.getResource()).getAttributes();
        assertEquals("schema_mismatch: " + why, refused(getCatalog(), "cite:" + name, TO, PUBLIC));
        layer = getCatalog().getLayerByName("sf:" + name);
        assertEquals(before, layer.getResource().getNativeName() + layer.getResource().getMetadata() + ((FeatureTypeInfo) layer.getResource()).getAttributes());
        assertEquals(tables, tables(PUBLIC, name));
        assertTrue(((FeatureTypeInfo) layer.getResource()).getFeatureSource(null, null).getFeatures().size() > 0);
    }

    @Test
    public void aChosenColumnFollowsTheNewType() throws Exception {
        draft("typed", 1);
        copy("typed");
        choose("typed", TO, columns("typed", TO));
        bind("typed", FROM, String.class, null);
        assertFalse(copy("typed").get("created").asBoolean());
        assertEquals("[0]", values("sf:typed", "n").toString());
        assertEquals(String.class, values("sf:typed", "n").get(0).getClass());

        // The old list comes back when the copy fails later.
        bind("typed", FROM, Long.class, null);
        assertTrue(refused(failing(LayerInfo.class, true), "cite:typed", TO, PUBLIC).endsWith("; nothing changed"));
        assertEquals(List.of("0"), values("sf:typed", "n"));
        assertEquals(columns("typed", TO).size(), getCatalog().getFeatureTypeByName(TO, "typed").getAttributes().size());

        // A type or an expression an administrator set cannot follow.
        bind("typed", TO, Integer.class, null);
        assertMismatch("typed", "the chosen columns of the target layer use 'n', whose type changed");
        bind("typed", TO, String.class, "strConcat(n, 'x')");
        assertMismatch("typed", "the chosen columns of the target layer use 'n', whose type changed");
    }

    void bind(String name, String workspace, Class<?> binding, String source) throws IOException {
        choose(name, workspace, List.of("geom", "n"));
        FeatureTypeInfo type = getCatalog().getFeatureTypeByName(workspace, name);
        AttributeTypeInfo n = type.getAttributes().stream().filter(c -> c.getName().equals("n")).findFirst().orElseThrow();
        n.setBinding(binding);
        n.setSource(source);
        getCatalog().save(type);
    }

    @Test
    public void refusesWhenAFilterOrDimensionNoLongerFits() throws Exception {
        draft("filtered", 1);
        copy("filtered");
        List<String> less = columns("filtered", FROM).stream().filter(c -> !c.equals("n")).toList();
        FeatureTypeInfo type = getCatalog().getFeatureTypeByName(TO, "filtered");
        type.setCqlFilter("n < 5");
        getCatalog().save(type);
        assertFalse(copy("filtered").get("created").asBoolean());
        choose("filtered", FROM, less);
        assertMismatch("filtered", "the filter of the target layer uses 'n', which the source no longer has");
        bind("filtered", FROM, String.class, null);
        assertMismatch("filtered", "the filter of the target layer uses 'n', whose type changed");
        choose("filtered", FROM, less);
        for (String key : List.of(ResourceInfo.TIME, ResourceInfo.ELEVATION)) {
            for (boolean end : List.of(false, true)) {
                DimensionInfoImpl dimension = new DimensionInfoImpl();
                dimension.setEnabled(true);
                dimension.setAttribute(end ? "geom" : "n");
                dimension.setEndAttribute(end ? "n" : null);
                type = getCatalog().getFeatureTypeByName(TO, "filtered");
                type.setCqlFilter(null);
                type.getMetadata().remove(ResourceInfo.TIME);
                type.getMetadata().put(key, dimension);
                getCatalog().save(type);
                assertMismatch("filtered", "the " + key + " dimension of the target layer uses 'n', which the source no longer has");
            }
        }
        type = getCatalog().getFeatureTypeByName(TO, "filtered");
        type.getMetadata().get(ResourceInfo.ELEVATION, DimensionInfo.class).setEnabled(false);
        getCatalog().save(type);
        assertFalse(copy("filtered").get("created").asBoolean());
    }

    @Test
    public void refusesToReplaceAnSqlView() throws Exception {
        draft("queried", 1);
        String table = copy("queried").get("nativeName").asText();
        draft("asked", 1);
        run(tool(new LayerTools(getCatalog()).tools(), "gs_create_sql_view"), Map.of("workspace", TO, "store", PUBLIC, "name", "asked", "geometry", "geom",
                "sql", "select * from " + (POSTGIS == null ? "" : PUBLIC + ".") + "\"" + table + "\"", "geometryType", "Point", "srid", 4326));
        assertMismatch("asked", "the target layer is an SQL view");
    }

    @Test
    public void refusesASystemColumnBeforeAnyWork() throws Exception {
        draft("systemic", 1);
        run(tool(new LayerTools(getCatalog()).tools(), "gs_create_sql_view"), Map.of("workspace", FROM, "store", DRAFTS, "name", "system_view", "geometry", "geom",
                "sql", "select n as \"xmin\", geom from " + (POSTGIS == null ? "" : DRAFTS + ".") + "systemic", "geometryType", "Point", "srid", 4326));
        DataStoreInfo info = getCatalog().getDataStoreByName(TO, PUBLIC);
        Object opened = getCatalog().getResourcePool().getDataStore(info);
        assertEquals("bad_column: PostgreSQL keeps the column name 'xmin' for itself; rename the column in the source", refused(getCatalog(), "cite:system_view", TO, PUBLIC));
        assertEquals(List.of(), tables(PUBLIC, "system_view"));
        assertSame(opened, getCatalog().getResourcePool().getDataStore(info));
    }

    @Test
    public void aFailureAfterTheOldTableIsGoneKeepsTheNewCopy() throws Exception {
        draft("late", 2);
        String old = copy("late").get("nativeName").asText();
        Catalog catalog = broken(store -> doAnswer(call -> {
            call.callRealMethod();
            throw new StackOverflowError();
        }).when(store).removeSchema(anyString()));
        assertThrows(StackOverflowError.class, () -> copy(catalog, "late"));
        String now = getCatalog().getFeatureTypeByName(TO, "late").getNativeName();
        assertNotEquals(old, now);
        assertEquals(List.of(now), tables(PUBLIC, "late"));
        assertEquals(2, values("sf:late", "n").size());
    }

    @Test
    public void aTableALayerStillNamesIsNotRemoved() throws Exception {
        draft("pinned", 2);
        copy("pinned");
        Catalog catalog = failing(LayerInfo.class, false);
        AtomicInteger saves = new AtomicInteger();
        doAnswer(call -> {
            if (saves.incrementAndGet() > 1) throw new IllegalStateException(SECRET);
            return call.callRealMethod();
        }).when(catalog).save(any(ResourceInfo.class));
        assertTrue(refused(catalog, "cite:pinned", TO, PUBLIC).endsWith("ask an administrator to check the target layer"));
        assertTrue(tables(PUBLIC, "pinned").contains(getCatalog().getFeatureTypeByName(TO, "pinned").getNativeName()));
        assertEquals(2, values("sf:pinned", "n").size());
    }

    List<String> columns(String name, String workspace) throws IOException {
        return getCatalog().getFeatureTypeByName(workspace, name).attributes().stream().map(AttributeTypeInfo::getName).toList();
    }

    void choose(String name, String workspace, List<String> names) throws IOException {
        FeatureTypeInfo type = getCatalog().getFeatureTypeByName(workspace, name);
        type.getAttributes().clear();
        List<AttributeTypeInfo> all = getCatalog().getResourcePool().getAttributes(type);
        type.getAttributes().addAll(all.stream().filter(c -> names.contains(c.getName())).toList());
        getCatalog().save(type);
    }

    static class CatalogRemovals extends AbstractCatalogListener {
        final List<Object> seen = new ArrayList<>();

        @Override
        public void handleRemoveEvent(CatalogRemoveEvent event) {
            seen.add(event.getSource());
        }
    }

    /** Stands for GeoWebCache, which is not in this module: the tool finds it by the name of its bean. */
    public static class TileCache {
        final List<String> emptied = new ArrayList<>();

        public void truncate(String layer) {
            if (layer.endsWith(":broken")) throw new IllegalStateException(SECRET);
            emptied.add(layer);
        }
    }

    @Test
    public void aSecondCopyEmptiesTheTileCache() throws Exception {
        TileCache tiles = new TileCache();
        DefaultListableBeanFactory beans = (DefaultListableBeanFactory) applicationContext.getBeanFactory();
        beans.registerSingleton("gwcFacade", tiles);
        try {
            draft("tiled", 1);
            copy("tiled");
            assertEquals(List.of(), tiles.emptied);
            group("tiled_group", "sf:tiled");
            group("other_group", "sf:PrimitiveGeoFeature");
            assertNull(copy("tiled").get("warnings"));
            assertEquals(List.of("sf:tiled", "sf:tiled_group"), tiles.emptied);
            tiles.emptied.clear();
            assertEquals("copy_failed: failed while publishing the layer; nothing changed", refused(failing(LayerInfo.class, true), "cite:tiled", TO, PUBLIC));
            assertEquals(List.of("sf:tiled", "sf:tiled_group"), tiles.emptied);
            tiles.emptied.clear();
            Catalog hidden = spy(getCatalog());  // the caller does not see the group
            doReturn(List.of()).when(hidden).getLayerGroups();
            copy(hidden, "tiled");
            assertEquals(List.of("sf:tiled", "sf:tiled_group"), tiles.emptied);
            draft("broken", 1);
            copy("broken");
            assertEquals("Old tiles of 'sf:broken' may still be shown until they expire", copy("broken").get("warnings").get(0).asText());
        } finally {
            beans.destroySingleton("gwcFacade");
        }
    }

    /** Saving an object of this kind fails once, before or after the change is made. */
    <T extends CatalogInfo> Catalog failing(Class<T> kind, boolean after) {
        Catalog catalog = spy(getCatalog());
        AtomicInteger calls = new AtomicInteger();
        org.mockito.stubbing.Answer<Object> answer = call -> {
            if (calls.incrementAndGet() > 1) return call.callRealMethod();
            if (after) call.callRealMethod();
            throw new IllegalStateException(SECRET);
        };
        if (kind == LayerInfo.class) {
            doAnswer(answer).when(catalog).save(any(LayerInfo.class));
            doAnswer(answer).when(catalog).add(any(LayerInfo.class));
        } else if (kind == StyleInfo.class) {
            doAnswer(answer).when(catalog).save(any(StyleInfo.class));
            doAnswer(answer).when(catalog).add(any(StyleInfo.class));
        } else {
            doAnswer(answer).when(catalog).save(any(ResourceInfo.class));
            doAnswer(answer).when(catalog).add(any(ResourceInfo.class));
        }
        return catalog;
    }

    @Test
    public void aStepThatFailsAfterItsWorkIsUndone() throws Exception {
        draft("held", 2);
        draft("unheld", 2);
        StyleInfo style = style(FROM, "undone_style", 7);
        setStyle("cite:held", style);
        setStyle("cite:unheld", style);
        copy("held");
        getCatalog().getResourcePool().writeStyle(style, new ByteArrayInputStream(SLD.formatted(30).getBytes(StandardCharsets.UTF_8)));
        FeatureTypeInfo source = getCatalog().getFeatureTypeByName(FROM, "held");
        source.setTitle("Another title");
        source.getKeywords().clear();
        getCatalog().save(source);
        ((SimpleFeatureStore) raw(FROM, DRAFTS).getFeatureSource("held")).modifyFeatures("n", 50L, Filter.INCLUDE);
        for (Class<? extends CatalogInfo> kind : List.of(LayerInfo.class, FeatureTypeInfo.class, StyleInfo.class)) {
            for (boolean after : List.of(false, true)) {
                FeatureTypeInfo before = getCatalog().getFeatureTypeByName(TO, "held");
                for (String name : List.of("held", "unheld")) {
                    assertEquals("copy_failed: failed while publishing the layer; nothing changed", refused(failing(kind, after), "cite:" + name, TO, PUBLIC));
                }
                LayerInfo layer = getCatalog().getLayerByName("sf:held");
                assertEquals("Title of held", layer.getResource().getTitle());
                assertEquals(before, layer.getResource());
                assertEquals(before.getKeywords(), layer.getResource().getKeywords());
                assertEquals(before.getMetadata(), layer.getResource().getMetadata());
                assertEquals("[0, 1]", values("sf:held", "n").toString());
                assertTrue(body(layer.getDefaultStyle()).contains("<Size>7<"));
                assertEquals(1, tables(PUBLIC, "held").size());
                assertNull(getCatalog().getLayerByName("sf:unheld"));
                assertNull(getCatalog().getFeatureTypeByName(TO, "unheld"));
                assertNull(getCatalog().getStyleByName(getCatalog().getWorkspaceByName(TO), "published_unheld"));
                assertEquals(List.of(), tables(PUBLIC, "unheld"));
            }
        }
        assertFalse(copy("held").get("created").asBoolean());
        assertEquals("[50, 50]", values("sf:held", "n").toString());
    }

    @Test
    public void anErrorOfTheMachineIsCleanedUpToo() throws Exception {
        draft("fatal", 1);
        Catalog catalog = broken(store -> doThrow(new StackOverflowError()).when(store).getFeatureWriterAppend(anyString(), any(Transaction.class)));
        assertThrows(StackOverflowError.class, () -> copy(catalog, "fatal"));
        assertEquals(List.of(), tables(PUBLIC, "fatal"));
        assertTrue(copy("fatal").get("created").asBoolean());
    }

    @Test
    public void leavesAStyleItDidNotMake() throws Exception {
        draft("dressed", 1);
        setStyle("cite:dressed", style(FROM, "dressed_style", 7));
        StyleInfo theirs = style(TO, "published_dressed", 40);
        assertRefused("name_taken", "cite:dressed", TO, PUBLIC);
        assertTrue(body(theirs).contains("<Size>40<"));
        assertNull(getCatalog().getLayerByName("sf:dressed"));
        assertEquals(List.of(), tables(PUBLIC, "dressed"));
        setStyle("cite:dressed", getCatalog().getStyleByName("line"));
        copy("dressed");
        setStyle("cite:dressed", getCatalog().getStyleByName(getCatalog().getWorkspaceByName(FROM), "dressed_style"));
        assertRefused("name_taken", "cite:dressed", TO, PUBLIC);
    }

    @Test
    public void keepsATableSomeoneElseMayUse() throws Exception {
        store("cdf", "copy_twin", PUBLIC);
        for (boolean view : List.of(false, true)) {
            String name = view ? "viewed" : "twinned";
            draft(name, 1);
            String table = copy(name).get("nativeName").asText();
            Map<String, Object> args = new HashMap<>(Map.of("workspace", "cdf", "store", "copy_twin", "name", "seen_" + name));
            if (view) args.put("sql", "select * from " + (POSTGIS == null ? "" : PUBLIC + ".") + "\"" + table + "\"");
            if (view) args.putAll(Map.of("geometry", "geom", "geometryType", "Point", "srid", 4326));
            else args.put("nativeName", table);
            run(tool(new LayerTools(getCatalog()).tools(), view ? "gs_create_sql_view" : "gs_publish_layer"), args);
            addLayerAccessRule("cdf", "*", AccessMode.READ, "ROLE_OTHER");
            addLayerAccessRule(TO, "*", AccessMode.WRITE, "ROLE_COPIER");
            try {
                login("copier", "x", "ROLE_COPIER");
                assertNull(getCatalog().getLayerByName("cdf:seen_" + name));
                assertEquals("[\"The replaced table '" + table + "' was not removed\"]", copy(name).get("warnings").toString());
            } finally {
                dropRules("cdf", TO);
            }
            assertTrue(tables(PUBLIC, name).contains(table));
        }
    }

    @Test
    public void aTableIsKnownByItsMarkNotItsName() throws Exception {
        String table = "marked_1234567890123";
        draft(TO, PUBLIC, table, 1);
        FeatureTypeInfo ft = getCatalog().getFeatureTypeByName(TO, table);
        ft.setName("marked");
        getCatalog().save(ft);
        draft("marked", 2);
        assertNull(copy("marked").get("warnings"));
        assertTrue(tables(PUBLIC, "marked").contains(table));

        String made = getCatalog().getFeatureTypeByName(TO, "marked").getNativeName();
        ft = getCatalog().getFeatureTypeByName(TO, "marked");
        ft.setNativeName(table);
        getCatalog().save(ft);
        copy("marked");
        assertTrue(tables(PUBLIC, "marked").containsAll(List.of(table, made)));
        assertEquals(3, tables(PUBLIC, "marked").size());
    }

    @Test
    public void neverTouchesATableThatWasThereBefore() throws Exception {
        draft("clock", 2);
        CopyTools.lastStamp = System.currentTimeMillis() + 1_000_000;
        String table = "clock_" + (CopyTools.lastStamp + 1);
        draft(TO, PUBLIC, table, 1);
        assertNotEquals(table, copy("clock").get("nativeName").asText());
        assertEquals("[0]", values("sf:" + table, "n").toString());
    }

    @Test
    public void aHiddenLayerTakesItsName() throws Exception {
        draft("masked", 1);
        draft("masked_group", 1);
        String table = copy("masked").get("nativeName").asText();
        group("masked_group", "sf:masked");
        addLayerAccessRule(TO, "*", AccessMode.WRITE, "ROLE_COPIER");
        addLayerAccessRule(TO, "masked", AccessMode.READ, "ROLE_OTHER");
        addLayerAccessRule(TO, "masked_group", AccessMode.READ, "ROLE_OTHER");
        try {
            login("copier", "x", "ROLE_COPIER");
            assertNull(getCatalog().getLayerByName("sf:masked"));
            for (String name : List.of("masked", "masked_group")) {
                assertEquals("name_taken: the target workspace has another layer of this name", refused(getCatalog(), "cite:" + name, TO, PUBLIC));
            }
        } finally {
            dropRules(TO);
        }
        assertEquals(List.of(table), tables(PUBLIC, "masked"));
    }

    @Test
    public void unknownColumnTypesBecomeText() throws Exception {
        assertEquals(String.class, CopyTools.columnType(java.util.UUID.class));
        assertEquals(String.class, CopyTools.columnType(Object.class));
        assertEquals(java.sql.Timestamp.class, CopyTools.columnType(java.sql.Timestamp.class));
        assertEquals("[a, null]", CopyTools.columnValue(new String[] {"a", null}, String.class));
        assertEquals("{a=1}", CopyTools.columnValue(Map.of("a", 1), String.class));
        assertNull(CopyTools.columnValue(null, String.class));
        assertEquals(5L, CopyTools.columnValue(5L, Long.class));
    }

    @Test
    public void oddColumnsOfPostgis() throws Exception {
        assumeTrue(POSTGIS != null);
        sql("DROP TABLE IF EXISTS copy_drafts.zoo; CREATE TABLE copy_drafts.zoo (id serial PRIMARY KEY, u uuid, j jsonb, a text[], b bytea, n numeric(12,3), s smallint, r real, "
                + "dd date, tt time, tz timestamptz, i inet, c char(3), geom geometry(Point,4326)); INSERT INTO copy_drafts.zoo (u, j, a, b, n, s, r, dd, tt, tz, i, c, geom) VALUES "
                + "('00000000-0000-0000-0000-00000000000a', '{\"k\": 1}', '{x,y}', '\\x01ff', 1234.567, 3, 1.5, '2026-01-02', '03:04:05', '2026-01-02 03:04:05+00', '10.0.0.1', 'abc', "
                + "'SRID=4326;POINT(1 2)'), (NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, 'SRID=4326;POINT(1 2)')");
        run(tool(new LayerTools(getCatalog()).tools(), "gs_publish_layer"), Map.of("workspace", FROM, "store", DRAFTS, "nativeName", "zoo"));
        assertEquals(2, copy("zoo").get("features").asInt());
        for (String c : List.of("n", "s", "r", "dd", "tt", "tz", "c")) assertEquals(c, values("cite:zoo", c), values("sf:zoo", c));
        assertEquals("[00000000-0000-0000-0000-00000000000a, null]", values("sf:zoo", "u").toString());
        assertTrue(java.util.Arrays.equals(new byte[] {1, -1}, (byte[]) values("sf:zoo", "b").get(0)));
        assertTrue(values("sf:zoo", "j").get(0).toString().contains("\"k\""));
    }

    @Test
    public void aFailedTableDoesNotBlockTheStore() throws Exception {
        draft("after", 2);
        DataStoreInfo info = getCatalog().getDataStoreByName(TO, PUBLIC);
        Object opened = getCatalog().getResourcePool().getDataStore(info);
        Catalog catalog = broken(store -> doAnswer(call -> {
            SimpleFeatureTypeBuilder b = new SimpleFeatureTypeBuilder();
            b.init(call.getArgument(0));
            b.add("odd", java.util.UUID.class);
            b.add("odder", Thread.class);
            raw(TO, PUBLIC).createSchema(b.buildFeatureType());
            throw new IOException(SECRET);
        }).when(store).createSchema(any()));
        String said = refused(catalog, "cite:after", TO, PUBLIC);
        assertTrue(said, said.startsWith("copy_failed: failed while creating the table"));
        assertEquals(List.of(), tables(PUBLIC, "after"));
        assertSame(opened, getCatalog().getResourcePool().getDataStore(info));
        assertEquals(2, copy("after").get("features").asInt());
    }

    @Test
    public void storeErrorsStayPrivate() throws Exception {
        draft("private", 1);
        DataStoreInfo info = spy(getCatalog().getDataStoreByName(TO, PUBLIC));
        doThrow(new IOException(SECRET)).when(info).getDataStore(any());
        Catalog catalog = spy(getCatalog());
        doReturn(info).when(catalog).getStoreByName(any(WorkspaceInfo.class), eq(PUBLIC), eq(StoreInfo.class));
        assertEquals("copy_failed: the target store cannot be opened; nothing changed", refused(catalog, "cite:private", TO, PUBLIC));

        raw(FROM, DRAFTS).removeSchema("private");
        getCatalog().getResourcePool().clear(getCatalog().getFeatureTypeByName(FROM, "private"));
        String gone = refused(getCatalog(), "cite:private", TO, PUBLIC);
        assertTrue(gone, gone.startsWith("copy_failed: "));
        assertEquals(List.of(), tables(PUBLIC, "private"));
    }

    @Test
    public void longAndOddNames() throws Exception {
        String stem = "a".repeat(40);
        for (String tail : List.of("b", "c")) draft(stem + tail, 1);
        String one = copy(stem + "b").get("nativeName").asText();
        String two = copy(stem + "c").get("nativeName").asText();
        assertTrue(one, one.matches(stem + "_\\d{13}") && two.matches(stem + "_\\d{13}") && !one.equals(two));
        assertTrue(("spatial_" + one).length() <= 63);
        copy(stem + "b");
        assertTrue(tables(PUBLIC, stem).contains(two));
        assertEquals(1, values("sf:" + stem + "c", "n").size());
        assertTrue(CopyTools.stamp() < CopyTools.stamp());

        draft("odd", 1);
        FeatureTypeInfo ft = getCatalog().getFeatureTypeByName(FROM, "odd");
        ft.setName("Đất-ở.1");
        getCatalog().save(ft);
        JsonNode r = copy("Đất-ở.1");
        assertEquals("sf:Đất-ở.1", r.get("name").asText());
        assertTrue(r.get("nativeName").asText(), r.get("nativeName").asText().matches("__t___1_\\d{13}"));
        assertFalse(copy("Đất-ở.1").get("created").asBoolean());
        assertEquals(1, tables(PUBLIC, "__t___1").size());
    }

    @Test
    public void keepsColumnsHeightsNullsAndEmptiness() throws Exception {
        SimpleFeatureTypeBuilder b = new SimpleFeatureTypeBuilder();
        b.setName("rich");
        b.add("fid_note", String.class);
        b.userData(org.geotools.util.factory.Hints.COORDINATE_DIMENSION, 3).add("shape", Point.class, CRS.decode("EPSG:3857", true));
        b.add("d", Double.class);
        b.add("flag", Boolean.class);
        b.add("t", java.sql.Timestamp.class);
        SimpleFeatureType type = b.buildFeatureType();
        DataStore drafts = raw(FROM, DRAFTS);
        drafts.createSchema(type);
        run(tool(new LayerTools(getCatalog()).tools(), "gs_publish_layer"), Map.of("workspace", FROM, "store", DRAFTS, "nativeName", "rich"));
        copy("rich");
        assertEquals(List.of(), values("sf:rich", "d"));
        assertEquals("EPSG:3857", getCatalog().getFeatureTypeByName(TO, "rich").getSRS());

        Point p = new GeometryFactory().createPoint(new Coordinate(1000, 2000, 30));
        var time = java.sql.Timestamp.valueOf("2026-01-02 03:04:05");
        List<SimpleFeature> rows = List.of(SimpleFeatureBuilder.build(type, new Object[] {"x", p, 1.5, true, time}, null),
                SimpleFeatureBuilder.build(type, new Object[] {null, null, null, null, null}, null));
        ((SimpleFeatureStore) drafts.getFeatureSource("rich")).addFeatures(new ListFeatureCollection(type, rows));
        assertEquals(2, copy("rich").get("features").asInt());
        for (String c : List.of("fid_note", "shape", "d", "flag", "t")) assertEquals(c, values("cite:rich", c), values("sf:rich", c));
    }

    @Test
    public void keepsAnExposedKeyColumn() throws Exception {
        draft("keyed", 2);
        DataStoreInfo store = getCatalog().getDataStoreByName(FROM, DRAFTS);
        store.getConnectionParameters().put("Expose primary keys", true);
        getCatalog().save(store);
        try {
            assertNotNull(getCatalog().getFeatureTypeByName(FROM, "keyed").getFeatureType().getDescriptor("fid"));
            assertEquals(2, copy("keyed").get("features").asInt());
            assertEquals(values("cite:keyed", "fid"), values("sf:keyed", "fid"));
            assertEquals("[0, 1]", values("sf:keyed", "n").toString());
        } finally {
            store = getCatalog().getDataStoreByName(FROM, DRAFTS);
            store.getConnectionParameters().remove("Expose primary keys");
            getCatalog().save(store);
        }
    }

    @Test
    public void callsRunOneAfterAnother() throws Exception {
        draft("busy", 20);
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        Catalog catalog = broken(store -> doAnswer(call -> {
            most.accumulateAndGet(inside.incrementAndGet(), Math::max);
            Thread.sleep(200);
            try {
                return call.callRealMethod();
            } finally {
                inside.decrementAndGet();
            }
        }).when(store).createSchema(any()));
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Callable<JsonNode> call = () -> {
                login("admin", "geoserver", "ROLE_ADMINISTRATOR");
                return copy(catalog, "busy");
            };
            int created = 0;
            for (Future<JsonNode> f : pool.invokeAll(List.of(call, call, call))) if (f.get().get("created").asBoolean()) created++;
            assertEquals(1, created);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, most.get());
        assertEquals(1, tables(PUBLIC, "busy").size());
        assertEquals(20, values("sf:busy", "n").size());
    }
}
