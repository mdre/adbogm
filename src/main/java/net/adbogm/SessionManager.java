package net.adbogm;

import com.arcadedb.database.Database;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.remote.RemoteDatabase;
import com.arcadedb.remote.grpc.RemoteGrpcDatabase;
import com.arcadedb.remote.grpc.RemoteGrpcServer;
import com.arcadedb.schema.DocumentType;

import net.adbogm.audit.Auditor;
import net.adbogm.exceptions.ClassToVertexNotFound;
import net.adbogm.exceptions.ConcurrentModification;
import net.adbogm.exceptions.IncorrectRIDField;
import net.adbogm.exceptions.NoOpenTx;
import net.adbogm.exceptions.NoUserLoggedIn;
import net.adbogm.exceptions.OGMException;
import net.adbogm.exceptions.ReferentialIntegrityViolation;
import net.adbogm.exceptions.UnknownObject;
import net.adbogm.exceptions.UnknownRID;
import net.adbogm.exceptions.UnmanagedObject;
import net.adbogm.exceptions.VertexJavaClassNotFound;
import net.adbogm.proxy.IObjectProxy;
import net.adbogm.security.UserSID;
import net.adbogm.utils.AgentDetector;
import net.dirtydetector.agent.ITransparentDirtyDetector;
import net.dirtydetector.agent.TransparentDirtyDetectorAgent;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.config.Configurator;

/**
 *
 * @author Marcelo D. Ré {@literal <marcelo.re@gmail.com>}
 */
public class SessionManager implements IActions.IStore, IActions.IGet, IActions.ITransactionHook {

    private final static Logger LOGGER = LogManager.getLogger(SessionManager.class.getName());

//    static {
//        Configurator.setLevel(SessionManager.class.getName(), LogginProperties.SessionManager);
//    }
    private String serverName;
    private int grpcPort;
    private int port;
    private String database;
    private String user;
    private String passwd;
    
    private RemoteGrpcServer grpcServer;
    
    // uso un solo objectMapper para ahorar memoria. Estas instancia se comparte entre las transacciones.
    private ObjectMapper objectMapper;
    
    public enum ActivationStrategy {
        CLASS_INSTRUMENTATION // modifica con un agente la clase para agregar la detección de escritura
    }
    
    private ActivationStrategy activationStrategy;
    
    private List<WeakReference<Transaction>> openTransactionsList = new ArrayList<>();
    private Transaction publicTransaction; 
    
    // usuario logueado sobre el que se ejecutan los controles de seguridad si corresponden
    private UserSID loggedInUser;
    
    //configs
    private final Config config = new Config();

    /**
     * Init a session manager over Http conection.
     * @param serverName
     * @param port
     * @param database
     * @param user
     * @param passwd 
     */
    public SessionManager(String serverName, int port, String database, String user, String passwd) {
        this.init(serverName, -1, port, database, user, passwd, true);
    }
    
    /**
     * Init a session manager over GRPC conection.
     * @param serverName
     * @param grpcPort
     * @param port
     * @param database
     * @param user
     * @param passwd 
     */
    public SessionManager(String serverName, int grpcPort, int port, String database, String user, String passwd) {
        this.init(serverName, grpcPort, port, database, user, passwd, true);
    }

    /**
     * Init a session manager over GRPC conection.
     * @param serverName
     * @param grpcPort
     * @param port
     * @param database
     * @param user
     * @param passwd 
     */
    public SessionManager(String serverName, int grpcPort, int port, String database, String user, String passwd, boolean loadAgent) {
        this.init(serverName, grpcPort, port, database, user, passwd, loadAgent);
    }
    
    private void init(String serverName, int grpcPort, int port, String database, String user, String passwd, boolean loadAgent) {
        LOGGER.log(Level.INFO, "ADBOGM Session Manager initialization...");

        this.serverName = serverName;
        this.grpcPort = grpcPort;
        this.port = port;
        this.database = database;
        this.user = user;
        this.passwd = passwd;
        this.objectMapper = new ObjectMapper();
        this.setActivationStrategy(ActivationStrategy.CLASS_INSTRUMENTATION, loadAgent);
     
        
        this.grpcServer = grpcPort>0?new RemoteGrpcServer(this.serverName, this.grpcPort, this.user, this.passwd, true, List.of(),30000,true):null;
//        try {
//            TransparentDirtyDetectorAgent.initialize();
//            TransparentDirtyDetectorAgent.get()
//                    .addDetector("net.adbogm.annotations.Entity")
//                    //.addIgnore("net.adbogm")
//                    //.addIgnore("org.gradle")
//                    ;
//            
//        } catch (TDDAgentInitializationException ex) {
//            LOGGER.log(Level.SEVERE, "Agent Initialization Error!!",ex);
//        }
        
    }

    
    /**
     * Establece la estrategia a utilizar para detectar los cambios en los objetos.
     * 
     * @param as Estrategia de detección de dirty.
     * @param loadAgent Determina si se debe cargar el agente.
     * @return this
     */    
    private SessionManager setActivationStrategy(ActivationStrategy as, boolean loadAgent) {
        this.activationStrategy = as;
        LOGGER.log(Level.DEBUG, "ActivationStrategy using {}", as);
        if (this.activationStrategy == ActivationStrategy.CLASS_INSTRUMENTATION && loadAgent) {
            loadAgent();
        }
        return this;
    }
    
    public ActivationStrategy getActivationStrategy() {
        return this.activationStrategy;
    }
    
    public void loadAgent() {
        LOGGER.log(Level.INFO, "initializing tdd-agent...");
        TransparentDirtyDetectorAgent.initialize();
//        TransparentDirtyDetectorAgent.get().addDetector("net.adbogm.annotations.Entity") ;
        TransparentDirtyDetectorAgent.get().enableDumpDebugDirectory("/tmp/1/asm") ;
    }
    
    /**
     * Returns if the agent is loaded.
     * @return 
     */
    public boolean isAgentLoaded() {
        return ITransparentDirtyDetector.class.isInstance(new AgentDetector());
    }
    
//    /**
//     * Retorna el factory inicializado por el SessionManager
//     * @return 
//     */
    public RemoteDatabase getDBTx() {
        RemoteDatabase dbTx = null;
        if (grpcPort>0) {
            RemoteGrpcDatabase gdb= new RemoteGrpcDatabase(this.grpcServer, serverName, grpcPort, port, database, user, passwd);
            dbTx = (RemoteDatabase)gdb;
        } else {
            dbTx = new RemoteDatabase(serverName, port, database, user, passwd);
        }
        dbTx.setTransactionIsolationLevel(Database.TRANSACTION_ISOLATION_LEVEL.REPEATABLE_READ);
        
        return dbTx;
    }
    
    /**
     * Inicia una transacción contra el servidor.
     */
    public void begin() {
        if (this.publicTransaction == null) {
            // si no hay una transacción creada, abrir una...
            publicTransaction = getNewTransaction();
        } else {
            this.publicTransaction.begin();
        }
    }

    /**
     * Devuelve una transacción privada. Los objetos solicitados a través de esta transacción se mantienen en 
     * forma independiente de los recuperados en otras, pero se comparte la comunicación subyacente a la base 
     * de datos.
     * 
     * @return un objeto Transaction para operar.
     */    
    public Transaction getNewTransaction() {
        Transaction t = new Transaction(this);
        openTransactionsList.add(new WeakReference<>(t));
        return t;
    }
    
    /**
     * Devuelve la transacción por defecto que está utilizando el SessionManager.
     * @return publicTransaction
     */
    public Transaction getCurrentTransaction() {
        return this.publicTransaction;
    }
    
    /**
     * Crea a un *NUEVO* vértice en la base de datos a partir del objeto. Retorna el RID del objeto que se agregó a la base.
     *
     * @param <T> clase base del objeto.
     * @param o objeto de referencia a almacenar.
     */
    @Override
    public synchronized <T> T store(T o) throws IncorrectRIDField, NoOpenTx, ClassToVertexNotFound {
        return this.publicTransaction.store(o);
    }

    /**
     * Remueve un vértice y todos los vértices apuntados por él y marcados con @RemoveOrphan
     *
     * @param toRemove referencia al objeto a remover
     */
    public void delete(Object toRemove) throws ReferentialIntegrityViolation, UnknownObject {
        this.publicTransaction.delete(toRemove);
    }
    
    
    /**
     * Marca un objecto como dirty para ser procesado en el commit
     *
     * @param o objeto de referencia.
     */
    public synchronized void setAsDirty(Object o) throws UnmanagedObject {
        this.publicTransaction.setAsDirty(o);
    }

    /**
     * Retorna el ObjectMapper asociado a la sesión
     *
     * @return retorna un mapa del objeto
     */
    public ObjectMapper getObjectMapper() {
        return this.objectMapper;
    }

    /**
     * Recupera el @RID asociado al objeto. Se debe tener en cuenta que si el objeto aún no se ha persistido la base devolverá un RID temporal con los
     * ids en negativo. Ej: #-10:-2
     *
     * @param o objeto de referencia
     * @return el RID del objeto o null.
     */
    public String getRID(Object o) {
        if ((o != null) && (o instanceof IObjectProxy)) {
            return ((IObjectProxy) o).___getRid();
        }
        return null;
    }

    /**
     * Persistir la información pendiente en la transacción.
     *
     * @throws ConcurrentModification Si un elemento fue modificado por una transacción anterior.
     * @throws OGMException Si ocurre alguna otra excepción de la base de datos.
     */
    public synchronized void commit() throws ConcurrentModification, OGMException {
        this.publicTransaction.commit();
    }

    @Override
    public synchronized void AddAfterBegin(QueryLanguage language, String query) {
        this.publicTransaction.AddAfterBegin(language, query);
    }

    @Override
    public synchronized void AddAfterBegin(QueryLanguage language, String query, Map<String, Object> params) {
        this.publicTransaction.AddAfterBegin(language, query, params);
    }

    @Override
    public synchronized void AddBeforeCommit(QueryLanguage language, String query) {
        this.publicTransaction.AddBeforeCommit(language, query);
    }

    @Override
    public synchronized void AddBeforeCommit(QueryLanguage language, String query, Map<String, Object> params) {
        this.publicTransaction.AddBeforeCommit(language, query, params);
    }

    /**
     * Transfiere todos los cambios de los objetos a las estructuras subyacentes.
     */
//    public synchronized void flush() {
//        
//        this.publicTransaction.flush();
//    }

    /**
     * Vuelve a cargar todos los objetos que han sido marcados como modificados con los datos desde las base.
     * Los objetos marcados como Dirty forman parte del siguiente commit
     */
    public synchronized void refreshDirtyObjects() {
        this.publicTransaction.refreshDirtyObjects();
    }

    
    /**
     * Vuelve a cargar el objeto con los datos desde las base.
     * Esta accion no se propaga sobre los objetos que lo componen.
     * 
     * @param o objeto recuperado de la base a ser actualizado.
     */
    public synchronized void refreshObject(IObjectProxy o) {
        this.publicTransaction.refreshObject(o);
    }
    
    
    /**
     * realiza un rollback sobre la transacción activa.
     */
    public synchronized void rollback() {
        this.publicTransaction.rollback();
    }

    /**
     * Finaliza la comunicación con la base.
     * Todas las transacciones abiertas son ROLLBACK y finalizadas.
     */
    public void shutdown() {
        if (this.publicTransaction != null)
            this.publicTransaction.close();
        for (WeakReference<Transaction> wtx : openTransactionsList) {
            Transaction tx = wtx.get();
            if (tx!=null) { 
                tx.close();
            }
        }
        if (this.grpcServer != null) {
            this.grpcServer.close();
        }
    }

    /**
     * Devuelve un objeto de comunicación con la base.
     *
     * @return retorna la referencia directa al driver del la base.
     */
    // FIXME: verificar urgente como se implementaría esto. 
    // public ODatabaseSession getGraphdb() {
    //     return this.publicTransaction.getCurrentGraphDb();
    // }
    
    
    /**
     * Retorna la cantidad de objetos marcados como Dirty. Utilizado para los test
     * @return retorna la cantidad de objetos marcados para el próximo commit
     */
    public int getDirtyCount() {
        return this.publicTransaction.getDirtyCount();
    }

    
    /**
     * Recupera un objecto desde la base a partir del RID del Vértice.
     *
     * @param rid: ID del vértice a recupear
     * @return Retorna un objeto de la clase javaClass del vértice.
     */
    @Override
    public Object get(String rid) throws UnknownRID, VertexJavaClassNotFound {
        return this.publicTransaction.get(rid);
    }

    
    /**
     * Recupera un objeto a partir de la clase y el RID correspondiente.
     *
     * @param <T> clase a devolver
     * @param type clase a devolver
     * @param rid RID del vértice de la base
     * @return objeto de la clase T
     * @throws UnknownRID si no se encuentra ningún vértice con ese RID
     */
    @Override
    public <T> T get(Class<T> type, String rid) throws UnknownRID {
        return this.publicTransaction.get(type, rid);
    }
    
    
    @Override
    public synchronized <T> T fetch(Class<T> type, String rid) {
        return this.publicTransaction.fetch(type, rid);
    }
    
    
    /**
     * Realiza un query direto a la base de datos y devuelve el resultado directamente sin procesarlo.
     *
     * @param sql sentencia a ejecutar 
     * @return resutado de la ejecución de la sentencia SQL
     */
    public ResultSet query(String sql) {
        return this.publicTransaction.query(sql);
    }

    /**
     * Ejecuta un comando que devuelve un número. El valor devuelto será el primero que se encuentre en la lista de resultado.
     *
     * @param sql comando a ejecutar
     * @param retVal nombre de la propiedad a devolver
     * @return retorna el valor de la propiedad indacada obtenida de la ejecución de la consulta
     *
     * ejemplo: int size = sm.query("select count(*) as size from TestData","size");
     */
    public long query(String sql, String retVal) {
        
        return this.publicTransaction.query(sql, retVal);
    }

    /**
     * Realiza un query direto a la base de datos y devuelve el resultado directamente sin procesarlo.
     *
     * @param sql sentencia a ejecutar
     * @param param parámetros a utilizar en el query
     * @return resutado de la ejecución de la sentencia SQL
     */
    public ResultSet query(String sql, Object... param) {
        return this.publicTransaction.query(sql, param);
    }
    
    public ResultSet query(String sql, Map params) {
        return this.publicTransaction.query(sql, params);
    }
    
    
    /**
     * Return all record of the reference class.
     * Devuelve todos los registros a partir de una clase base.
     *
     * @param <T> Reference class
     * @param clazz reference class 
     * @return return a list of object of the refecence class.
     */
    public <T> List<T> query(Class<T> clazz) {
        return this.publicTransaction.query(clazz);
    }

    /**
     * Devuelve todos los registros a partir de una clase base en una lista, filtrando los datos por lo que se agregue en el body.
     *
     * @param <T> clase base que se utilizará para el armado de la lista
     * @param clase clase base.
     * @param body cuerpo a agregar a la sentencia select. Ej: "where ...."
     * @return Lista con todos los objetos recuperados.
     */
    public <T> List<T> query(Class<T> clase, String body) {
        return this.publicTransaction.query(clase, body);
    }

    /**
     * Ejecuta un prepared query y devuelve una lista de la clase indicada.
     *
     * @param <T> clase de referencia para crear la lista de resultados
     * @param clase clase de referencia
     * @param sql comando a ejecutar 
     * @param param parámetros extras para el query parametrizado.
     * @return una lista de la clase solicitada con los objetos lazy inicializados.
     */
    public <T> List<T> query(Class<T> clase, String sql, Object... param) {
        
        return this.publicTransaction.query(clase, sql, param);
    }

    /**
     * Ejecuta un prepared query y devuelve una lista de la clase indicada.
     * Esta consulta acepta parámetros por nombre. 
     * Ej:
     * <pre> {@code 
     *  Map<String, Object> params = new HashMap<String, Object>();
     *  params.put("theName", "John");
     *  params.put("theSurname", "Smith");
     *
     *  graph.command(
     *       new OCommandSQL("UPDATE Customer SET local = true WHERE name = :theName and surname = :theSurname")
     *      ).execute(params)
     *  );
     *  }
     * </pre>
     * @param <T> clase de referencia para crear la lista de resultados
     * @param clase clase de referencia
     * @param language lenguaje a utilizar
     * @param query comando a ejecutar
     * @param params parámetros extras para el query parametrizado.
     * @return una lista de la clase solicitada con los objetos lazy inicializados.
     */
    public <T> List<T> query(Class<T> clase, QueryLanguage language, String query, Map params) {
        return this.publicTransaction.query(clase, language, query, params);
    }

    public <T> List<T> query(Class<T> clase, String sql, HashMap<String,Object> param) {
        return this.publicTransaction.query(clase, sql, param);
    }
    
    
    
    /**
     * Devuelve el objecto de definición de la clase en la base.
     *
     * @param clase nombre de la clase
     * @return Type o null si la clase no existe
     */
    public DocumentType getDBClass(String clase) {
        return this.publicTransaction.getDBType(clase);
    }

    /**
     * Comienza a auditar los objetos y los persiste con el nombre de usuario.
     *
     * @param user UserSID String only.
     */
    public void setAuditOnUser(String user) {
        this.publicTransaction.setAuditOnUser(user);
    }

    /**
     * Comienza a auditar los objetos y los persiste con el nombre de usuario actualmente logueado.
     *
     */
    public void setAuditOnUser() throws NoUserLoggedIn {
        this.publicTransaction.setAuditOnUser();
    }

    /**
     * Establece el usuario actualmente logueado.
     * 
     * @param usid referencia al usuario
     */
    public void setLoggedInUser(UserSID usid) {
        this.loggedInUser = usid;
    }

    /**
     * Realiza una auditoría a partir del objeto indicado.
     *
     * @param o IOBjectProxy a auditar
     * @param at AuditType
     * @param label etiqueta de referencia
     * @param data objeto a loguear con un toString
     */
    public void auditLog(IObjectProxy o, int at, String label, Object data) {
        if (this.publicTransaction.isAuditing()) {
            this.publicTransaction.auditLog(o, at, label, data);
        }
    }

    /**
     * Determina si se está guardando un log de auditoría.
     * @return true Si la auditoría está activa.
     */
    public boolean isAuditing() {
        return this.publicTransaction.isAuditing();
    }
    
    Auditor getAuditor() {
        return this.publicTransaction.getAuditor();
    }
    
    public UserSID getLoggedInUser() {
        return this.loggedInUser;
    }
    
    
    public SessionManager setClassLevelLog(Class<?> clazz, Level level) {
        Configurator.setLevel(clazz, level);
        return this;
    }
    
    
    public int openTransactionsCount() {
        return (int)openTransactionsList.stream().filter(w -> w.get() != null).count();
    }

    
    public Config getConfig() {
        return config;
    }
    
}
