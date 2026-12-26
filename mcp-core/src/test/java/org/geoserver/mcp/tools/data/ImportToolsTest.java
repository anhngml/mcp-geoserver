package org.geoserver.mcp.tools.data;

import static org.geoserver.mcp.tools.data.GeoJsonTableTest.LINE;
import static org.geoserver.mcp.tools.data.GeoJsonTableTest.POINT;
import static org.geoserver.mcp.tools.data.GeoJsonTableTest.SQUARE;
import static org.geoserver.mcp.tools.data.GeoJsonTableTest.collection;
import static org.geoserver.mcp.tools.data.GeoJsonTableTest.feature;
import static org.geoserver.mcp.tools.data.GeoJsonTableTest.read;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.geoserver.catalog.Catalog;
import org.geoserver.catalog.DataStoreInfo;
import org.geoserver.catalog.FeatureTypeInfo;
import org.geoserver.catalog.StoreInfo;
import org.geoserver.catalog.WorkspaceInfo;
import org.geoserver.mcp.McpToolTestSupport;
import org.geoserver.mcp.settings.McpSettings;
import org.geoserver.mcp.tool.CommandTrace;
import org.geoserver.mcp.tool.GsTool;
import org.geoserver.mcp.tool.ToolContext;
import org.geoserver.mcp.tool.ToolException;
import org.geoserver.mcp.tools.catalog.LayerTools;
import org.geoserver.security.AccessMode;
import org.geoserver.security.impl.DataAccessRule;
import org.geoserver.security.impl.DataAccessRuleDAO;
import org.geotools.api.data.DataAccess;
import org.geotools.api.data.DataStore;
import org.geotools.api.data.SimpleFeatureStore;
import org.geotools.api.feature.simple.SimpleFeature;
import org.geotools.data.simple.SimpleFeatureIterator;
import org.junit.Before;
import org.junit.Test;

public class ImportToolsTest extends McpToolTestSupport {
    static final String WS = "cite";
    static final String STORE = "drafts";
    static final String SECRET = "jdbc:postgresql://db.internal/x INSERT INTO";

    @Before
    public void store() throws Exception {
        login("admin", "geoserver", "ROLE_ADMINISTRATOR");
        Catalog c = getCatalog();
        if (c.getDataStoreByName(WS, STORE) != null) return;
        DataStoreInfo ds = c.getFactory().createDataStore();
        ds.setName(STORE);
        ds.setType("GeoPackage");
        ds.setWorkspace(c.getWorkspaceByName(WS));
        ds.setEnabled(true);
        ds.getConnectionParameters().put("dbtype", "geopkg");
        ds.getConnectionParameters().put("database", new File(getTestData().getDataDirectoryRoot(), "drafts.gpkg").toURI().toString());
        ds.getConnectionParameters().put("read_only", false);
        c.add(ds);
    }

    GsTool importer(Catalog catalog, LayerTools layers) {
        return tool(new ImportTools(catalog, layers).tools(), "gs_import_features");
    }

    GsTool importer() {
        return importer(getCatalog(), new LayerTools(getCatalog()));
    }

    static Map<String, Object> args(String name, String geojson) {
        return new HashMap<>(Map.of("workspace", WS, "store", STORE, "name", name, "geojson", read(geojson)));
    }

    DataStore raw() throws IOException {
        return (DataStore) getCatalog().getDataStoreByName(WS, STORE).getDataStore(null);
    }

    boolean hasTable(String name) throws IOException {
        return Arrays.asList(raw().getTypeNames()).contains(name);
    }

    void assertNothing(String name) throws IOException {
        assertFalse(name, hasTable(name));
        assertNull(getCatalog().getFeatureTypeByName(WS, name));
        assertNull(getCatalog().getLayerByName(WS + ":" + name));
    }

    String refused(GsTool tool, Map<String, Object> args) {
        String message = assertThrows(ToolException.class, () -> run(tool, args)).getMessage();
        assertFalse(message, message.contains("\n") || message.contains("internal"));
        return message;
    }

    @Test
    public void importsPoints() throws Exception {
        Map<String, Object> args = args("xa", collection(
                feature(POINT, "{\"Tên xã\":\"A\",\"Dân số\":10}"),
                feature("{\"type\":\"Point\",\"coordinates\":[109.5,12.5]}", "{\"Tên xã\":\"B\",\"Dân số\":20}"),
                feature("{\"type\":\"Point\",\"coordinates\":[109.9,12.9]}", "{\"Tên xã\":\"C\",\"Dân số\":null}")));
        args.put("title", "Xã");
        args.put("abstract", "Thử");
        args.put("keywords", List.of("sample:one", "two"));
        JsonNode r = run(importer(), args);
        assertEquals("cite:xa", r.get("name").asText());
        assertEquals("EPSG:4326", r.get("srs").asText());
        assertTrue(r.get("created").asBoolean());
        assertNull(r.get("warnings"));
        assertEquals(3, r.get("features").asInt());
        assertEquals(json.readTree("[{\"property\":\"Tên xã\",\"name\":\"ten_xa\",\"type\":\"String\"},"
                + "{\"property\":\"Dân số\",\"name\":\"dan_so\",\"type\":\"Long\"}]"), r.get("columns"));

        FeatureTypeInfo ft = getCatalog().getFeatureTypeByName(WS, "xa");
        assertEquals("Xã", ft.getTitle());
        assertEquals("Thử", ft.getAbstract());
        assertTrue(ft.keywordValues().containsAll(List.of("sample:one", "two")));
        assertEquals(109.2, ft.getNativeBoundingBox().getMinX(), 1e-9);
        assertEquals(12.9, ft.getNativeBoundingBox().getMaxY(), 1e-9);
        assertEquals(String.class, ft.getFeatureType().getDescriptor("ten_xa").getType().getBinding());
        assertNotNull(getCatalog().getLayerByName("cite:xa"));

        JsonNode read = json.readTree(((org.geoserver.mcp.tool.Payloads.RawJson) runRaw(
                tool(new DataTools(getCatalog(), null).tools(), "gs_query_features"), ctx(), Map.of("layer", "cite:xa"))).json());
        assertEquals(3, read.get("returned").asInt());
        assertEquals("A", read.get("features").get(0).get("properties").get("ten_xa").asText());
        assertEquals(20, read.get("features").get(1).get("properties").get("dan_so").asLong());
        assertEquals(109.2, read.get("features").get(0).get("geometry").get("coordinates").get(0).asDouble(), 1e-9);
    }

    @Test
    public void refusesBadData() throws Exception {
        String crs = "{\"crs\":{\"type\":\"name\",\"properties\":{\"name\":\"EPSG:3857\"}},";
        for (String geojson : List.of(
                collection(feature(POINT, "{}"), feature(LINE, "{}")),
                collection(feature("{\"type\":\"GeometryCollection\",\"geometries\":[" + POINT + "]}", "{}")),
                collection(feature("{\"type\":\"Point\",\"coordinates\":[12.2,109.2]}", "{}")),
                collection(feature(POINT, "{}")).replaceFirst("\\{", crs),
                collection(feature(POINT, "{\"a\":{\"b\":1}}")))) {
            refused(importer(), args("bad", geojson));
            assertNothing("bad");
        }
    }

    @Test
    public void refusesBadArguments() throws Exception {
        String ok = collection(feature(POINT, "{}"));
        for (String name : List.of("Bad", "1a", "a-b", "a b", "đ", "a".repeat(64), "a\n")) refused(importer(), args(name, ok));
        Map<String, Object> args = args("noargs", ok);
        args.remove("geojson");
        assertTrue(refused(importer(), args).contains("'geojson'"));
        args = args("noargs", ok);
        args.put("workspace", "wcs");
        args.put("store", "BlueMarble");
        assertTrue(refused(importer(), args).contains("vector stores only"));
        args = args("noargs", ok);
        args.put("store", "nope");
        assertEquals("Store 'cite:nope' not found", refused(importer(), args));
    }

    @Test
    public void longestNameWorks() throws Exception {
        String name = "a".repeat(63);
        assertTrue(run(importer(), args(name, collection(feature(POINT, "{}")))).get("created").asBoolean());
        assertTrue(hasTable(name));
    }

    @Test
    public void promotesToMulti() throws Exception {
        run(importer(), args("zones", collection(
                feature("{\"type\":\"Polygon\",\"coordinates\":" + SQUARE + "}", "{}"),
                feature("{\"type\":\"MultiPolygon\",\"coordinates\":[" + SQUARE + "]}", "{}"))));
        assertEquals("MultiPolygon", getCatalog().getFeatureTypeByName(WS, "zones").getFeatureType().getGeometryDescriptor().getType().getBinding().getSimpleName());
        try (SimpleFeatureIterator it = raw().getFeatureSource("zones").getFeatures().features()) {
            while (it.hasNext()) assertEquals("MultiPolygon", it.next().getDefaultGeometry().getClass().getSimpleName());
        }
    }

    @Test
    public void limits() throws Exception {
        ToolContext three = new ToolContext(false, new CommandTrace(), null, "", McpSettings.DEFAULTS.withLimits(false, 100, 3));
        String[] points = Collections.nCopies(3, feature(POINT, "{}")).toArray(String[]::new);
        assertEquals(3, ((Map<?, ?>) runRaw(importer(), three, args("full", collection(points)))).get("features"));
        String[] four = Collections.nCopies(4, feature(POINT, "{}")).toArray(String[]::new);
        assertThrows(ToolException.class, () -> runRaw(importer(), three, args("over", collection(four))));
        assertThrows(ToolException.class, () -> runRaw(importer(), three, args("over", collection())));
        assertNothing("over");
    }

    @Test
    public void refusesWithoutWriteRule() throws Exception {
        addLayerAccessRule(WS, "*", AccessMode.READ, "*");
        addLayerAccessRule(WS, "*", AccessMode.WRITE, "ROLE_EDITOR");
        try {
            login("reader", "x", "ROLE_READER");
            assertTrue(refused(importer(), args("denied", collection(feature(POINT, "{}")))).contains("no write access"));
            login("editor", "x", "ROLE_EDITOR");
            assertTrue(run(importer(), args("allowed", collection(feature(POINT, "{}")))).get("created").asBoolean());
        } finally {
            login("admin", "geoserver", "ROLE_ADMINISTRATOR");
            DataAccessRuleDAO rules = DataAccessRuleDAO.get();
            for (DataAccessRule rule : List.copyOf(rules.getRules())) if (WS.equals(rule.getRoot())) rules.removeRule(rule);
            rules.storeRules();
        }
        assertNothing("denied");
    }

    @Test
    public void refusesExistingNames() throws Exception {
        String one = collection(feature(POINT, "{\"a\":1}"));
        run(importer(), args("taken", one));
        assertTrue(refused(importer(), args("taken", collection(feature(POINT, "{\"a\":2}")))).contains("already exists"));
        getCatalog().remove(getCatalog().getLayerByName("cite:taken"));
        assertTrue(refused(importer(), args("taken", one)).contains("already exists"));
        getCatalog().remove(getCatalog().getFeatureTypeByName(WS, "taken"));
        assertTrue(refused(importer(), args("taken", one)).contains("already has a table"));
        try (SimpleFeatureIterator it = raw().getFeatureSource("taken").getFeatures().features()) {
            SimpleFeature f = it.next();
            assertEquals(1L, ((Number) f.getAttribute("a")).longValue());
            assertFalse(it.hasNext());
        }
    }

    interface Break {
        void apply(DataStore store) throws Exception;
    }

    GsTool broken(Break rule) throws Exception {
        DataStoreInfo real = getCatalog().getDataStoreByName(WS, STORE);
        DataStore target = spy(raw());
        rule.apply(target);
        DataStoreInfo info = spy(real);
        doReturn(target).when(info).getDataStore(any());
        Catalog catalog = spy(getCatalog());
        doReturn(info).when(catalog).getStoreByName(any(WorkspaceInfo.class), eq(STORE), eq(StoreInfo.class));
        return importer(catalog, new LayerTools(getCatalog()));
    }

    @Test
    public void leavesNothingBehind() throws Exception {
        String one = collection(feature(POINT, "{\"a\":1}"));
        GsTool insertFails = broken(store -> doAnswer(call -> {
            SimpleFeatureStore writer = spy((SimpleFeatureStore) call.callRealMethod());
            doAnswer(add -> {
                add.callRealMethod();
                throw new IOException(SECRET);
            }).when(writer).addFeatures(any(org.geotools.feature.FeatureCollection.class));
            return writer;
        }).when(store).getFeatureSource(anyString()));
        assertEquals("Import failed while writing the features; nothing was kept", refused(insertFails, args("halfway", one)));
        assertNothing("halfway");

        GsTool indexFails = broken(store -> doAnswer(call -> {
            call.callRealMethod();
            throw new IOException(SECRET);
        }).when(store).createSchema(any()));
        assertEquals("Import failed while creating the table; nothing was kept", refused(indexFails, args("halfway", one)));
        assertNothing("halfway");

        GsTool publishFails = importer(getCatalog(), new LayerTools(getCatalog()) {
            @Override
            public Map<String, Object> publishVector(ToolContext ctx, DataStoreInfo store, VectorRequest req) throws Exception {
                super.publishVector(ctx, store, req);
                throw new IOException(SECRET);
            }
        });
        assertEquals("Import failed while publishing the layer; nothing was kept", refused(publishFails, args("halfway", one)));
        assertNothing("halfway");

        GsTool publishWarns = importer(getCatalog(), new LayerTools(getCatalog()) {
            @Override
            public Map<String, Object> publishVector(ToolContext ctx, DataStoreInfo store, VectorRequest req) throws Exception {
                Map<String, Object> out = super.publishVector(ctx, store, req);
                out.put("warnings", List.of("Bounds not computed: " + SECRET));
                return out;
            }
        });
        refused(publishWarns, args("halfway", one));
        assertNothing("halfway");
        assertTrue(run(importer(), args("halfway", one)).get("created").asBoolean());
    }

    @Test
    public void saysWhenTheTableCannotBeRemoved() throws Exception {
        GsTool stuck = broken(store -> {
            doThrow(new IOException(SECRET)).when(store).getFeatureSource(anyString());
            doThrow(new IOException(SECRET)).when(store).removeSchema(anyString());
        });
        assertTrue(refused(stuck, args("stuck", collection(feature(POINT, "{}")))).contains("'stuck' could not be removed"));
        assertTrue(hasTable("stuck"));
    }

    @Test
    public void storeErrorsStayPrivate() throws Exception {
        Map<String, Object> args = args("private", collection(feature(POINT, "{}")));
        GsTool unreadable = broken(store -> doThrow(new IOException(SECRET)).when(store).getTypeNames());
        assertEquals("Store 'cite:drafts' cannot be read", refused(unreadable, args));

        Catalog catalog = spy(getCatalog());
        DataStoreInfo info = spy(getCatalog().getDataStoreByName(WS, STORE));
        doReturn(info).when(catalog).getStoreByName(any(WorkspaceInfo.class), eq(STORE), eq(StoreInfo.class));
        doThrow(new IOException(SECRET)).when(info).getDataStore(any());
        assertEquals("Store 'cite:drafts' cannot be opened", refused(importer(catalog, new LayerTools(catalog)), args));
        doReturn(mock(DataAccess.class)).when(info).getDataStore(any());
        assertEquals("Store 'cite:drafts' cannot hold new tables", refused(importer(catalog, new LayerTools(catalog)), args));
        assertNothing("private");
    }
}
