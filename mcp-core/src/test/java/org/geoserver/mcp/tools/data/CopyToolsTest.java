package org.geoserver.mcp.tools.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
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
import org.geoserver.catalog.Catalog;
import org.geoserver.catalog.DataStoreInfo;
import org.geoserver.catalog.FeatureTypeInfo;
import org.geoserver.catalog.Keyword;
import org.geoserver.catalog.LayerGroupInfo;
import org.geoserver.catalog.LayerInfo;
import org.geoserver.catalog.StoreInfo;
import org.geoserver.catalog.StyleInfo;
import org.geoserver.catalog.WorkspaceInfo;
import org.geoserver.mcp.McpToolTestSupport;
import org.geoserver.mcp.tool.ToolException;
import org.geoserver.mcp.tools.catalog.LayerTools;
import org.geoserver.security.AccessMode;
import org.geoserver.security.impl.DataAccessRule;
import org.geoserver.security.impl.DataAccessRuleDAO;
import org.geotools.api.data.DataStore;
import org.geotools.api.data.SimpleFeatureStore;
import org.geotools.api.data.Transaction;
import org.geotools.api.feature.simple.SimpleFeature;
import org.geotools.api.feature.simple.SimpleFeatureType;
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

public class CopyToolsTest extends McpToolTestSupport {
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

    void store(String ws, String name) throws IOException {
        Catalog c = getCatalog();
        if (c.getDataStoreByName(ws, name) != null) return;
        DataStoreInfo ds = c.getFactory().createDataStore();
        ds.setName(name);
        ds.setType("GeoPackage");
        ds.setWorkspace(c.getWorkspaceByName(ws));
        ds.setEnabled(true);
        ds.getConnectionParameters().put("dbtype", "geopkg");
        ds.getConnectionParameters().put("database", new File(getTestData().getDataDirectoryRoot(), name + ".gpkg").toURI().toString());
        ds.getConnectionParameters().put("read_only", false);
        c.add(ds);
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
        LayerGroupInfo group = getCatalog().getFactory().createLayerGroup();
        group.setName("grouped");
        group.setWorkspace(getCatalog().getWorkspaceByName(TO));
        group.getLayers().add(getCatalog().getLayerByName("sf:wanted"));
        group.getStyles().add(null);
        group.setBounds(new ReferencedEnvelope(0, 1, 0, 1, CRS.decode("EPSG:4326")));
        getCatalog().add(group);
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
            assertEquals("copy_failed: failed while publishing the layer; nothing changed", refused(noNewLayer(), "cite:ruled", TO, PUBLIC));
        } finally {
            login("admin", "geoserver", "ROLE_ADMINISTRATOR");
            DataAccessRuleDAO rules = DataAccessRuleDAO.get();
            for (DataAccessRule rule : List.copyOf(rules.getRules())) if (List.of(FROM, TO).contains(rule.getRoot())) rules.removeRule(rule);
            rules.storeRules();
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

        assertKeeps(noNewLayer(), "publishing the layer");
        assertFalse(copy("kept").get("created").asBoolean());
        assertTrue(body(getCatalog().getLayerByName("sf:kept").getDefaultStyle()).contains("<Size>30<"));
        assertEquals(1, tables(PUBLIC, "kept").size());
    }

    /** Refuses every new layer, lets an old one back in. */
    Catalog noNewLayer() {
        Catalog catalog = spy(getCatalog());
        doAnswer(call -> {
            if (((LayerInfo) call.getArgument(0)).getId() == null) throw new IllegalStateException(SECRET);
            return call.callRealMethod();
        }).when(catalog).add(any(LayerInfo.class));
        return catalog;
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
        assertTrue(r.get("warnings").get(0).asText(), r.get("warnings").get(0).asText().matches("The replaced table 'heavy_\\d{13}' could not be removed"));
        assertEquals(2, tables(PUBLIC, "heavy").size());
    }

    @Test
    public void keepsATableItDidNotMake() throws Exception {
        draft("handmade", 3);
        draft(TO, PUBLIC, "handmade", 1);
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

    @Test
    public void aGroupKeepsItsMember() throws Exception {
        draft("member", 1);
        String table = copy("member").get("nativeName").asText();
        LayerGroupInfo group = getCatalog().getFactory().createLayerGroup();
        group.setName("holder");
        group.setWorkspace(getCatalog().getWorkspaceByName(TO));
        group.getLayers().add(getCatalog().getLayerByName("sf:member"));
        group.getStyles().add(null);
        group.setBounds(new ReferencedEnvelope(0, 1, 0, 1, CRS.decode("EPSG:4326")));
        getCatalog().add(group);
        assertEquals("copy_failed: failed while publishing the layer; nothing changed", refused(getCatalog(), "cite:member", TO, PUBLIC));
        assertEquals(List.of(table), tables(PUBLIC, "member"));
        assertEquals(1, values("sf:member", "n").size());
        assertEquals("sf:member", getCatalog().getLayerGroupByName(getCatalog().getWorkspaceByName(TO), "holder").getLayers().get(0).prefixedName());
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
