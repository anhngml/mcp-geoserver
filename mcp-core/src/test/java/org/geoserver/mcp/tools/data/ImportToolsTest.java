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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.geoserver.catalog.Catalog;
import org.geoserver.catalog.CatalogInfo;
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
        for (String name : List.of("Bad", "1a", "a-b", "a b", "đ", "a".repeat(51), "a\n")) refused(importer(), args(name, ok));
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
        String name = "a".repeat(50);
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
            dropRules();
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

    void dropRules() throws IOException {
        login("admin", "geoserver", "ROLE_ADMINISTRATOR");
        DataAccessRuleDAO rules = DataAccessRuleDAO.get();
        for (DataAccessRule rule : List.copyOf(rules.getRules())) if (WS.equals(rule.getRoot())) rules.removeRule(rule);
        rules.storeRules();
    }

    List<Object> rows(String table) throws IOException {
        List<Object> out = new ArrayList<>();
        try (SimpleFeatureIterator it = raw().getFeatureSource(table).getFeatures().features()) {
            while (it.hasNext()) out.add(((Number) it.next().getAttribute("a")).longValue());
        }
        return out;
    }

    static SimpleFeatureStore addsThenFails(SimpleFeatureStore real) throws IOException {
        SimpleFeatureStore writer = spy(real);
        doAnswer(add -> {
            add.callRealMethod();
            throw new IOException(SECRET);
        }).when(writer).addFeatures(any(org.geotools.feature.FeatureCollection.class));
        return writer;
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
        GsTool insertFails = broken(store -> doAnswer(call -> addsThenFails((SimpleFeatureStore) call.callRealMethod())).when(store).getFeatureSource(anyString()));
        assertEquals("Import failed while writing the features; nothing was kept", refused(insertFails, args("halfway", one)));
        assertNothing("halfway");

        GsTool publishFails = importer(getCatalog(), new LayerTools(getCatalog()) {
            @Override
            public Map<String, Object> publishVector(ToolContext ctx, DataStoreInfo store, VectorRequest req, List<CatalogInfo> added) throws Exception {
                super.publishVector(ctx, store, req, added);
                throw new IOException(SECRET);
            }
        });
        assertEquals("Import failed while publishing the layer; nothing was kept", refused(publishFails, args("halfway", one)));
        assertNothing("halfway");

        GsTool publishWarns = importer(getCatalog(), new LayerTools(getCatalog()) {
            @Override
            public Map<String, Object> publishVector(ToolContext ctx, DataStoreInfo store, VectorRequest req, List<CatalogInfo> added) throws Exception {
                Map<String, Object> out = super.publishVector(ctx, store, req, added);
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
    public void aTableThatStaysIsEmpty() throws Exception {
        GsTool stuck = broken(store -> {
            doAnswer(call -> addsThenFails((SimpleFeatureStore) call.callRealMethod())).when(store).getFeatureSource(anyString());
            doThrow(new IOException(SECRET)).when(store).removeSchema(anyString());
        });
        refused(stuck, args("emptied", collection(feature(POINT, "{\"a\":1}"))));
        assertEquals(List.of(), rows("emptied"));
    }

    @Test
    public void refusesNamesTheStoreKeeps() throws Exception {
        for (String name : List.of("geometry_columns", "geography_columns", "raster_columns", "raster_overviews", "spatial_ref_sys", "spatial_ref_sys2", "gt_pk_metadata")) {
            assertTrue(refused(importer(), args(name, collection(feature(POINT, "{}")))).contains("reserved"));
            assertNothing(name);
        }
        assertTrue(run(importer(), args("my_geometry_columns", collection(feature(POINT, "{}")))).get("created").asBoolean());
    }

    @Test
    public void removesALayerTheCallerMayNotRead() throws Exception {
        addLayerAccessRule(WS, "*", AccessMode.READ, "*");
        addLayerAccessRule(WS, "*", AccessMode.WRITE, "ROLE_EDITOR");
        addLayerAccessRule(WS, "unseen", AccessMode.READ, "ROLE_OTHER");
        try {
            login("editor", "x", "ROLE_EDITOR");
            assertEquals("Import failed while publishing the layer; nothing was kept",
                    refused(importer(), args("unseen", collection(feature(POINT, "{}")))));
        } finally {
            dropRules();
        }
        assertNothing("unseen");
    }

    @Test
    public void leavesTheTableOfAnotherProcess() throws Exception {
        GsTool late = broken(store -> doAnswer(call -> {
            run(importer(), args("contested", collection(feature(POINT, "{\"a\":7}"))));
            return call.callRealMethod();
        }).when(store).createSchema(any()));
        String message = refused(late, args("contested", collection(feature(POINT, "{\"a\":8}"))));
        assertTrue(message, message.contains("was not removed"));
        assertEquals(List.of(7L), rows("contested"));
        assertNotNull(getCatalog().getLayerByName("cite:contested"));
    }

    @Test
    public void saysWhatAFailedCreationLeft() throws Exception {
        String one = collection(feature(POINT, "{}"));
        GsTool nothingMade = broken(store -> doThrow(new IOException(SECRET)).when(store).createSchema(any()));
        assertEquals("Import failed while creating the table; nothing was kept", refused(nothingMade, args("unmade", one)));

        GsTool indexFails = broken(store -> doAnswer(call -> {
            call.callRealMethod();
            throw new IOException(SECRET);
        }).when(store).createSchema(any()));
        assertTrue(refused(indexFails, args("halfmade", one)).contains("a table 'halfmade' is there now"));
        assertTrue(hasTable("halfmade"));

        GsTool goesAway = broken(store -> {
            doThrow(new IOException(SECRET)).when(store).createSchema(any());
            doReturn(new String[0]).doThrow(new IOException(SECRET)).when(store).getTypeNames();
        });
        assertTrue(refused(goesAway, args("unknown", one)).contains("may be left"));
    }

    @Test
    public void onlyOneOfTwoEqualCallsWins() throws Exception {
        CountDownLatch both = new CountDownLatch(2);
        GsTool shared = broken(store -> doAnswer(call -> {
            both.countDown();
            both.await(2, TimeUnit.SECONDS);
            return call.callRealMethod();
        }).when(store).createSchema(any()));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<String>> calls = List.of(call(shared, 1), call(shared, 2));
            List<String> said = new ArrayList<>();
            for (Future<String> f : pool.invokeAll(calls)) said.add(f.get());
            String winner = said.get(0).startsWith("created") ? said.get(0) : said.get(1);
            String loser = said.get(0).startsWith("created") ? said.get(1) : said.get(0);
            assertTrue(said.toString(), loser.contains("already"));
            assertEquals(said.toString(), "created " + rows("both").get(0), winner);
            assertEquals(1, rows("both").size());
        } finally {
            pool.shutdownNow();
        }
        assertNotNull(getCatalog().getLayerByName("cite:both"));
    }

    Callable<String> call(GsTool tool, int value) {
        return () -> {
            login("admin", "geoserver", "ROLE_ADMINISTRATOR");
            try {
                run(tool, args("both", collection(feature(POINT, "{\"a\":" + value + "}"))));
                return "created " + value;
            } catch (ToolException e) {
                return e.getMessage();
            }
        };
    }

    @Test
    public void refusesTextThatCannotBeStored() throws Exception {
        String ok = collection(feature(POINT, "{}"));
        for (Object bad : Arrays.asList("a\\b", "", "  ", null, "a\u0000b", "a\ud800")) {
            Map<String, Object> args = args("untold", ok);
            args.put("keywords", Arrays.asList("fine", bad));
            String message = refused(importer(), args);
            assertTrue(message, message.startsWith("keywords[1] "));
            assertNothing("untold");
        }
        for (String key : List.of("title", "abstract")) {
            for (String bad : List.of("a\u0000b", "a\u000bb", "a\udc00b", "a\uffff")) {
                Map<String, Object> args = args("untold", ok);
                args.put(key, bad);
                assertTrue(refused(importer(), args).startsWith(key + " "));
            }
        }
        assertNothing("untold");
        Map<String, Object> args = args("told", ok);
        args.put("title", "Xã 🌊");
        args.put("abstract", "a\n\tb");
        args.put("keywords", List.of("null", "a/b"));
        run(importer(), args);
        assertEquals("Xã 🌊", getCatalog().getFeatureTypeByName(WS, "told").getTitle());
        assertTrue(getCatalog().getFeatureTypeByName(WS, "told").keywordValues().containsAll(List.of("null", "a/b")));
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
