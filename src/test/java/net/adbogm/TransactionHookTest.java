package net.adbogm;

import com.arcadedb.database.RID;
import com.arcadedb.graph.Edge;
import com.arcadedb.graph.Vertex;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.adbogm.exceptions.OGMException;
import org.junit.After;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import org.junit.Before;
import org.junit.Test;
import test.SimpleVertex;
import test.SimpleVertexEx;

/**
 * Tests para IActions.ITransactionHook (AddAfterBegin / AddBeforeCommit).
 */
public class TransactionHookTest {

    private SessionManager sm;

    @Before
    public void setUp() {
        sm = SetupSessionManager.getSessionManager();
        sm.begin();
    }

    @After
    public void tearDown() {
        sm.shutdown();
    }

    private SimpleVertex newSimpleVertex(String s) {
        SimpleVertex sv = new SimpleVertex();
        sv.setS(s);
        return sv;
    }

    private long countOutEdges(String fromRid, String edgeType) {
        Vertex v = sm.getCurrentTransaction().getCurrentGraphDb().lookupByRID(new RID(fromRid), true).asVertex();
        long count = 0;
        for (Edge ignored : v.getEdges(Vertex.DIRECTION.OUT, edgeType)) {
            count++;
        }
        return count;
    }

    private boolean edgeExists(String fromRid, String toRid, String edgeType) {
        Vertex v = sm.getCurrentTransaction().getCurrentGraphDb().lookupByRID(new RID(fromRid), true).asVertex();
        for (Edge e : v.getEdges(Vertex.DIRECTION.OUT, edgeType)) {
            if (toRid.equals(e.getIn().toString())) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void hooksDoNotOpenTransactionUntilCommit() {
        Transaction t = sm.getCurrentTransaction();
        assertFalse(t.getCurrentGraphDb().isTransactionActive());

        String marker = "hook-no-tx-" + UUID.randomUUID();
        SimpleVertexEx sv = sm.store(new SimpleVertexEx());
        String tempRid = sm.getRID(sv);
        assertTrue(tempRid.startsWith("#-1:"));

        // Encolar hooks tanto vía Transaction como vía SessionManager
        t.AddAfterBegin(QueryLanguage.SQL,
                "DELETE FROM SimpleVertex WHERE s = :marker",
                Map.of("marker", marker));
        sm.AddBeforeCommit(QueryLanguage.SQL,
                "UPDATE " + tempRid + " SET s = :marker",
                Map.of("marker", marker));

        // Ninguna operación previa a commit debe abrir la transacción física
        assertFalse(t.getCurrentGraphDb().isTransactionActive());

        sm.commit();
        assertFalse(t.getCurrentGraphDb().isTransactionActive());

        String realRid = sm.getRID(sv);
        assertFalse(realRid.startsWith("#-1:"));

        t.clearCache();
        SimpleVertexEx reloaded = sm.get(SimpleVertexEx.class, realRid);
        assertEquals(marker, reloaded.getS());
    }

    @Test
    public void beforeCommitCreatesEdgeBetweenNewVerticesSql() {
        SimpleVertexEx parent = sm.store(new SimpleVertexEx());
        String parentTempRid = sm.getRID(parent);
        assertEquals("#-1:1", parentTempRid);

        // Crear >10 vértices nuevos para validar que #-1:1 no colisiona con #-1:10
        List<SimpleVertex> children = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            children.add(sm.store(newSimpleVertex("child-" + i)));
        }
        SimpleVertex child10 = children.get(8); // #-1:10
        String child10TempRid = sm.getRID(child10);
        assertEquals("#-1:10", child10TempRid);

        sm.AddBeforeCommit(QueryLanguage.SQL,
                "CREATE EDGE SimpleVertexEx_alSV FROM " + parentTempRid + " TO " + child10TempRid);

        assertFalse(sm.getCurrentTransaction().getCurrentGraphDb().isTransactionActive());

        sm.commit();
        assertFalse(sm.getCurrentTransaction().getCurrentGraphDb().isTransactionActive());

        String parentRealRid = sm.getRID(parent);
        String child10RealRid = sm.getRID(child10);
        assertFalse(parentRealRid.startsWith("#-1:"));
        assertFalse(child10RealRid.startsWith("#-1:"));

        assertEquals(1, countOutEdges(parentRealRid, "SimpleVertexEx_alSV"));
        assertTrue(edgeExists(parentRealRid, child10RealRid, "SimpleVertexEx_alSV"));
    }

    @Test
    public void beforeCommitWithNamedParamsSqlAndOpenCypher() {
        SimpleVertexEx parentSql = sm.store(new SimpleVertexEx());
        SimpleVertex childSql = sm.store(newSimpleVertex("sql-param-child"));

        SimpleVertexEx parentCypher = sm.store(new SimpleVertexEx());
        SimpleVertex childCypher = sm.store(newSimpleVertex("cypher-param-child"));

        sm.AddBeforeCommit(QueryLanguage.SQL,
                "CREATE EDGE SimpleVertexEx_alSV FROM :from TO :to",
                Map.of("from", sm.getRID(parentSql), "to", sm.getRID(childSql)));

        sm.AddBeforeCommit(QueryLanguage.OPENCYPHER,
                "MATCH (a), (b) WHERE ID(a) = $from AND ID(b) = $to CREATE (a)-[:SimpleVertexEx_alSV]->(b)",
                Map.of("from", sm.getRID(parentCypher), "to", sm.getRID(childCypher)));

        sm.commit();
        assertFalse(sm.getCurrentTransaction().getCurrentGraphDb().isTransactionActive());

        assertTrue(edgeExists(sm.getRID(parentSql), sm.getRID(childSql), "SimpleVertexEx_alSV"));
        assertTrue(edgeExists(sm.getRID(parentCypher), sm.getRID(childCypher), "SimpleVertexEx_alSV"));
    }

    @Test
    public void executionOrderAfterBeginBeforeNodesAndBeforeCommitAfterNodes() {
        String tag = "hook-order-" + UUID.randomUUID();
        SimpleVertexEx existing = sm.store(new SimpleVertexEx());
        existing.setS(tag);
        sm.commit();

        sm.getCurrentTransaction().clearCache();

        SimpleVertexEx created = sm.store(new SimpleVertexEx());
        created.setS(tag);
        String createdTempRid = sm.getRID(created);

        // afterBegin limpia registros previos con el tag antes de persistir `created`
        sm.AddAfterBegin(QueryLanguage.SQL,
                "DELETE FROM SimpleVertex WHERE s = :tag",
                Map.of("tag", tag));
        // beforeCommit actualiza el vértice recién persistido, prevaleciendo sobre store()
        sm.AddBeforeCommit(QueryLanguage.SQL,
                "UPDATE " + createdTempRid + " SET s = :updatedTag",
                Map.of("updatedTag", tag + "-updated"));

        sm.commit();

        assertEquals(0, sm.query("SELECT count(*) as cnt FROM SimpleVertex WHERE s = '" + tag + "'", "cnt"));
        assertEquals(1, sm.query("SELECT count(*) as cnt FROM SimpleVertex WHERE s = '" + tag + "-updated'", "cnt"));

        sm.getCurrentTransaction().clearCache();
        SimpleVertexEx reloaded = sm.get(SimpleVertexEx.class, sm.getRID(created));
        assertEquals(tag + "-updated", reloaded.getS());
    }

    @Test
    public void rollbackClearsHooks() {
        String tag = "hook-rb-" + UUID.randomUUID();
        SimpleVertexEx sv = sm.store(new SimpleVertexEx());
        sv.setS("initial-" + tag);
        sm.commit();

        String realRid = sm.getRID(sv);
        sm.AddAfterBegin(QueryLanguage.SQL,
                "UPDATE " + realRid + " SET s = :val",
                Map.of("val", "after-begin-" + tag));
        sm.AddBeforeCommit(QueryLanguage.SQL,
                "UPDATE " + realRid + " SET s = :val",
                Map.of("val", "before-commit-" + tag));

        sm.rollback();
        assertFalse(sm.getCurrentTransaction().getCurrentGraphDb().isTransactionActive());

        // Un commit posterior no debe ejecutar los hooks descartados
        sm.commit();
        sm.getCurrentTransaction().clearCache();
        SimpleVertexEx reloaded = sm.get(SimpleVertexEx.class, realRid);
        assertEquals("initial-" + tag, reloaded.getS());
    }

    @Test
    public void hooksNotReExecutedAfterSuccessfulCommit() {
        SimpleVertexEx sv = sm.store(new SimpleVertexEx());
        String tempRid = sm.getRID(sv);

        sm.AddBeforeCommit(QueryLanguage.SQL, "UPDATE " + tempRid + " SET i = i + 1");
        sm.commit();

        String realRid = sm.getRID(sv);
        sm.getCurrentTransaction().clearCache();
        SimpleVertexEx afterFirst = sm.get(SimpleVertexEx.class, realRid);
        int expected = afterFirst.getI();

        // Segundo commit no debe volver a incrementar `i`
        sm.commit();
        sm.getCurrentTransaction().clearCache();
        SimpleVertexEx afterSecond = sm.get(SimpleVertexEx.class, realRid);
        assertEquals(expected, afterSecond.getI());
    }

    @Test
    public void retryCommitAfterFailureWithHooksAndNewVertices() {
        SimpleVertexEx existing = sm.store(new SimpleVertexEx());
        sm.commit();
        String existingUuid = existing.getUuid();

        SimpleVertexEx parent = sm.store(new SimpleVertexEx());
        String originalParentUuid = parent.getUuid();
        parent.setUuid(existingUuid); // provoca fallo por clave duplicada en primer commit

        SimpleVertex child = sm.store(newSimpleVertex("retry-hook-child"));

        sm.AddBeforeCommit(QueryLanguage.SQL,
                "CREATE EDGE SimpleVertexEx_alSV FROM " + sm.getRID(parent) + " TO " + sm.getRID(child));

        try {
            sm.commit();
            fail("Se esperaba excepción por UUID duplicado en el primer commit.");
        } catch (Exception ex) {
            assertFalse(sm.getCurrentTransaction().getCurrentGraphDb().isTransactionActive());
            assertTrue(sm.getRID(parent).startsWith("#-1:"));
            assertTrue(sm.getRID(child).startsWith("#-1:"));
        }

        // Corregir el UUID y reintentar el commit
        parent.setUuid(originalParentUuid);
        sm.commit();
        assertFalse(sm.getCurrentTransaction().getCurrentGraphDb().isTransactionActive());

        String parentRealRid = sm.getRID(parent);
        String childRealRid = sm.getRID(child);
        assertNotNull(parentRealRid);
        assertNotNull(childRealRid);
        assertFalse(parentRealRid.startsWith("#-1:"));
        assertFalse(childRealRid.startsWith("#-1:"));
        assertTrue(edgeExists(parentRealRid, childRealRid, "SimpleVertexEx_alSV"));
    }

    @Test
    public void beforeCommitFailsOnDeletedOrUnknownTempRid() {
        // Caso 1: RID temporal inexistente
        sm.store(new SimpleVertexEx());
        sm.AddBeforeCommit(QueryLanguage.SQL, "UPDATE #-1:999999 SET s = 'nope'");

        assertThrows(OGMException.class, () -> sm.commit());
        assertFalse(sm.getCurrentTransaction().getCurrentGraphDb().isTransactionActive());
        sm.rollback();

        // Caso 2: vértice nuevo eliminado antes del commit
        SimpleVertexEx toDelete = sm.store(new SimpleVertexEx());
        String deletedTempRid = sm.getRID(toDelete);
        sm.delete(toDelete);
        sm.AddBeforeCommit(QueryLanguage.SQL, "UPDATE " + deletedTempRid + " SET s = 'nope'");

        assertThrows(OGMException.class, () -> sm.commit());
        assertFalse(sm.getCurrentTransaction().getCurrentGraphDb().isTransactionActive());
        sm.rollback();
    }

    @Test
    public void invalidArgumentsThrowIllegalArgumentException() {
        assertThrows(IllegalArgumentException.class,
                () -> sm.AddAfterBegin(null, "SELECT 1"));
        assertThrows(IllegalArgumentException.class,
                () -> sm.AddAfterBegin(QueryLanguage.SQL, null));
        assertThrows(IllegalArgumentException.class,
                () -> sm.AddAfterBegin(QueryLanguage.SQL, "   "));
        assertThrows(IllegalArgumentException.class,
                () -> sm.AddBeforeCommit(null, "SELECT 1"));
        assertThrows(IllegalArgumentException.class,
                () -> sm.AddBeforeCommit(QueryLanguage.SQL, ""));
        assertThrows(IllegalArgumentException.class,
                () -> sm.AddAfterBegin(null, "SELECT 1", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> sm.AddBeforeCommit(QueryLanguage.SQL, "   ", Map.of()));
    }
}
