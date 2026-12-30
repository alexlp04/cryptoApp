//! Servidor MCP (stdio) de CryptoApp: traduce herramientas a llamadas a su API REST.
//!
//! - `CRYPTOAPP_API_URL`: por defecto `http://127.0.0.1:8080/api/v1`.
//! - `CRYPTOAPP_API_TOKEN_FILE`: fichero con el token de consulta.
//! - `CRYPTOAPP_API_CONTROL_TOKEN_FILE`: fichero con el token de control. Sin él, las herramientas que cambian
//!   algo ni siquiera se ofrecen.
//!
//! stdout es el canal del protocolo: cualquier aviso va a stderr.

use std::{
    env,
    error::Error,
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
    time::Duration,
};

use reqwest::{Client, Method};
use rmcp::{
    ServerHandler, ServiceExt,
    handler::server::{router::tool::ToolRouter, wrapper::Parameters},
    schemars::{self, JsonSchema},
    tool, tool_handler, tool_router,
    transport::stdio,
};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};

#[derive(Clone)]
struct CryptoApp {
    http: Client,
    url: String,
    token: String,
    /// Dónde dejar las contraseñas de los usuarios creados: la carpeta del token de control.
    secrets: PathBuf,
    router: ToolRouter<Self>,
}

#[derive(Deserialize, JsonSchema)]
struct Estrategia {
    /// Id de la estrategia (sale de `estrategias`)
    id: u64,
}

#[derive(Deserialize, JsonSchema)]
struct Posiciones {
    /// Id de la estrategia (sale de `estrategias`)
    id: u64,
    /// true para las ya cerradas; por defecto, las abiertas
    #[serde(default)]
    cerradas: bool,
}

#[derive(Deserialize, Serialize, JsonSchema)]
struct NuevaWallet {
    /// Nombre de un usuario que ya exista en CryptoApp
    usuario: String,
    nombre: String,
    /// Saldo ficticio inicial, en USDT
    saldo: f64,
}

#[derive(Deserialize, Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
struct NuevaEstrategia {
    /// Nombre de la clase, p. ej. BreakoutStrategy (solo con timeframe 12h)
    estrategia: String,
    /// Modelo entrenado, solo para operar con IA
    #[serde(default)]
    modelo: Option<String>,
    /// 1m, 5m, 15m, 1h, 4h, 12h o 1d
    timeframe: String,
    /// Pares de Binance, p. ej. ["BTCUSDT", "ETHUSDT"]
    simbolos: Vec<String>,
    /// Id de la wallet de papel (sale de `wallets`)
    wallet_id: u64,
    /// Capital ficticio que se reserva para la estrategia
    capital: f64,
    /// Fracción del capital que se pierde si salta el stop: 0.02 es un 2 %, máximo 0.10
    riesgo: f64,
    /// Exchange cuya comisión por lado se simula: bit2me (0,60 %, por defecto), bitvavo (0,25 %) o binance (0,10 %)
    #[serde(default)]
    exchange: Option<String>,
}

#[derive(Deserialize, JsonSchema)]
struct Trabajo {
    /// Id del trabajo (lo devuelve quien lo lanza; también sale en `trabajos`)
    id: u64,
}

#[derive(Deserialize, JsonSchema)]
struct NuevoUsuario {
    /// De 3 a 32 caracteres: letras, números, `_`, `.` o `-`
    nombre: String,
}

#[derive(Deserialize, Serialize, JsonSchema)]
struct Velas {
    /// Pares de Binance, p. ej. ["BTCUSDT"]
    simbolos: Vec<String>,
    /// 1m, 5m, 15m, 1h, 4h, 12h o 1d
    timeframe: String,
    /// Días de histórico; sin él, los recomendados para el timeframe
    #[serde(default)]
    dias: Option<u32>,
}

#[derive(Deserialize, Serialize, JsonSchema)]
struct Backtest {
    /// Nombre de la clase (sale de `catalogo`)
    estrategia: String,
    /// Modelo entrenado, solo para probar con IA
    #[serde(default)]
    modelo: Option<String>,
    timeframe: String,
    simbolos: Vec<String>,
    /// Capital inicial; 10000 por defecto
    #[serde(default)]
    capital: Option<f64>,
    /// Fracción del capital que se pierde si salta el stop: 0.02 es un 2 %, máximo 0.10
    riesgo: f64,
    /// Exchange cuya comisión por lado se simula: bit2me (0,60 %, por defecto), bitvavo (0,25 %) o binance (0,10 %)
    #[serde(default)]
    exchange: Option<String>,
    /// Primer día a probar, AAAA-MM-DD en UTC, incluido; sin él, desde la primera vela
    #[serde(default)]
    desde: Option<String>,
    /// Último día a probar, AAAA-MM-DD en UTC, incluido; sin él, hasta la última vela
    #[serde(default)]
    hasta: Option<String>,
}

#[derive(Deserialize, Serialize, JsonSchema)]
struct Entrenamiento {
    /// random_forest, xgboost, lightgbm, svm, logistic_regression o neural_network (esta no funciona en la Raspberry Pi)
    modelo: String,
    /// Estrategia cuyos indicadores usa el modelo (sale de `catalogo`)
    estrategia: String,
    timeframe: String,
    simbolo: String,
    /// Días de histórico; sin él, los recomendados para el timeframe
    #[serde(default)]
    dias: Option<u32>,
    /// P. ej. {"n_estimators": 300, "max_depth": 8}
    #[serde(default)]
    hiperparametros: Option<Map<String, Value>>,
}

#[derive(Deserialize, Serialize, JsonSchema)]
struct Optimizacion {
    /// random_forest, xgboost, lightgbm, svm o neural_network (esta no funciona en la Raspberry Pi)
    modelo: String,
    /// Estrategia cuyos indicadores usa el modelo (sale de `catalogo`)
    estrategia: String,
    timeframe: String,
    simbolo: String,
    /// Días de histórico; sin él, los recomendados para el timeframe
    #[serde(default)]
    dias: Option<u32>,
    /// Combinaciones a probar; 100 por defecto. Cada una tarda segundos o minutos
    #[serde(default)]
    pruebas: Option<u32>,
}

#[tool_router(router = consultas)]
impl CryptoApp {
    #[tool(
        description = "Salud de la app: UP, o DOWN si alguna estrategia activa se quedó sin proceso. También la última copia de la base y si está atrasada",
        annotations(read_only_hint = true)
    )]
    async fn estado(&self) -> Result<String, String> {
        self.get("status").await
    }

    #[tool(
        description = "Todas las estrategias: estado, símbolos, capital, riesgo abierto y nº de posiciones abiertas",
        annotations(read_only_hint = true)
    )]
    async fn estrategias(&self) -> Result<String, String> {
        self.get("strategies").await
    }

    #[tool(
        description = "Posiciones de una estrategia: lado, precio de entrada, stop, objetivo, PnL y comisiones",
        annotations(read_only_hint = true)
    )]
    async fn posiciones(&self, Parameters(p): Parameters<Posiciones>) -> Result<String, String> {
        let state = if p.cerradas { "closed" } else { "open" };
        self.get(&format!("strategies/{}/positions?state={state}", p.id)).await
    }

    #[tool(
        description = "Resultado de una estrategia: operaciones ganadas y perdidas, PnL neto, comisiones y su evolución",
        annotations(read_only_hint = true)
    )]
    async fn resultados(&self, Parameters(e): Parameters<Estrategia>) -> Result<String, String> {
        self.get(&format!("strategies/{}/pnl", e.id)).await
    }

    #[tool(
        description = "Movimientos contables de una estrategia, los más recientes primero",
        annotations(read_only_hint = true)
    )]
    async fn movimientos(&self, Parameters(e): Parameters<Estrategia>) -> Result<String, String> {
        self.get(&format!("strategies/{}/ledger", e.id)).await
    }

    #[tool(description = "Wallets y sus saldos", annotations(read_only_hint = true))]
    async fn wallets(&self) -> Result<String, String> {
        self.get("wallets").await
    }

    #[tool(
        description = "Estrategias que se pueden lanzar o probar y modelos ya entrenados",
        annotations(read_only_hint = true)
    )]
    async fn catalogo(&self) -> Result<String, String> {
        self.get("catalog").await
    }

    #[tool(
        description = "Datos externos guardados: por serie, su último valor y fecha; por fuente de titulares, cuántos hay \
            (sin sus textos); y el error de cada fuente que falla",
        annotations(read_only_hint = true)
    )]
    async fn datos_externos(&self) -> Result<String, String> {
        self.get("external").await
    }

    #[tool(
        description = "Trabajos largos (velas, backtest, entrenar, optimizar) desde que arrancó la app, los más recientes primero; el resultado, con `trabajo`",
        annotations(read_only_hint = true)
    )]
    async fn trabajos(&self) -> Result<String, String> {
        self.get("jobs").await
    }

    #[tool(
        description = "Estado y resultado de un trabajo largo. EN_COLA y EN_MARCHA: aún no ha acabado, vuelve a mirarlo más tarde",
        annotations(read_only_hint = true)
    )]
    async fn trabajo(&self, Parameters(t): Parameters<Trabajo>) -> Result<String, String> {
        self.get(&format!("jobs/{}", t.id)).await
    }
}

#[tool_router(router = control)]
impl CryptoApp {
    #[tool(
        description = "Crea una wallet de papel (dinero ficticio) para un usuario existente",
        annotations(read_only_hint = false, destructive_hint = false)
    )]
    async fn crear_wallet(&self, Parameters(w): Parameters<NuevaWallet>) -> Result<String, String> {
        self.post("wallets", &w).await
    }

    #[tool(
        description = "Lanza una estrategia en paper trading: reserva el capital y empieza a operar sola con dinero ficticio",
        annotations(read_only_hint = false, destructive_hint = false)
    )]
    async fn lanzar_estrategia(&self, Parameters(e): Parameters<NuevaEstrategia>) -> Result<String, String> {
        self.post("strategies", &e).await
    }

    #[tool(
        description = "Pausa una estrategia. No cierra sus posiciones, pero mientras esté parada nadie vigila sus stops",
        annotations(read_only_hint = false, destructive_hint = true, idempotent_hint = true)
    )]
    async fn parar_estrategia(&self, Parameters(e): Parameters<Estrategia>) -> Result<String, String> {
        self.post(&format!("strategies/{}/stop", e.id), &()).await
    }

    #[tool(
        description = "Reanuda una estrategia pausada",
        annotations(read_only_hint = false, destructive_hint = false, idempotent_hint = true)
    )]
    async fn reanudar_estrategia(&self, Parameters(e): Parameters<Estrategia>) -> Result<String, String> {
        self.post(&format!("strategies/{}/start", e.id), &()).await
    }

    #[tool(
        description = "Termina una estrategia para siempre y devuelve los fondos a la wallet. Sus posiciones abiertas se cierran al \
            precio de mercado, con su ganancia o pérdida; si Binance no da el precio, falla sin cambiar nada. No se puede deshacer ni reanudar: confírmalo antes con el usuario",
        annotations(read_only_hint = false, destructive_hint = true)
    )]
    async fn terminar_estrategia(&self, Parameters(e): Parameters<Estrategia>) -> Result<String, String> {
        self.post(&format!("strategies/{}/terminate", e.id), &()).await
    }

    #[tool(
        description = "Crea un usuario de CryptoApp. Genera su contraseña y la guarda en un fichero privado de la máquina \
            donde corre este servidor; devuelve la ruta, nunca la contraseña",
        annotations(read_only_hint = false, destructive_hint = false)
    )]
    async fn crear_usuario(&self, Parameters(u): Parameters<NuevoUsuario>) -> Result<String, String> {
        let (path, password) = new_password(&self.secrets, &u.nombre)?;
        let result = self
            .post("users", &json!({"nombre": u.nombre, "password": password}))
            .await;
        // Solo si la API lo rechaza: tras un corte puede que el usuario sí exista y esta sea su única contraseña.
        if result.as_ref().is_err_and(|e| e.starts_with("HTTP 4"))
            && let Err(e) = tokio::fs::remove_file(&path).await
        {
            eprintln!("no se pudo borrar {}: {e}", path.display());
        }
        result.map(|body| {
            format!(
                "{body}. Contraseña en {} (solo la lee tu usuario del sistema)",
                path.display()
            )
        })
    }

    #[tool(
        description = "Descarga o completa las velas de Binance que falten. Trabajo largo: devuelve su id, míralo con `trabajo`",
        annotations(read_only_hint = false, destructive_hint = false, idempotent_hint = true)
    )]
    async fn descargar_velas(&self, Parameters(v): Parameters<Velas>) -> Result<String, String> {
        self.post("jobs/fetch", &v).await
    }

    #[tool(
        description = "Prueba una estrategia con las velas ya descargadas (usa antes `descargar_velas`), todas las monedas \
            juntas y con un solo capital, como en vivo, con la comisión del exchange elegido y deslizamiento. El resultado \
            trae `cartera`: ganancia total y anual, sharpe, peor caída, operaciones, comisiones, compras rechazadas, la \
            comparación con comprar y mantener y el desglose por año. Trabajo largo: devuelve su id, míralo con `trabajo`",
        annotations(read_only_hint = false, destructive_hint = false)
    )]
    async fn backtest(&self, Parameters(b): Parameters<Backtest>) -> Result<String, String> {
        self.post("jobs/backtest", &b).await
    }

    #[tool(
        description = "Entrena un modelo (descarga las velas que falten). Solo sustituye al que hubiera igual si su F1 supera \
            la referencia sin modelo; si no, el resultado dice por qué. Trabajo largo: devuelve su id, míralo con `trabajo`",
        annotations(read_only_hint = false, destructive_hint = true)
    )]
    async fn entrenar(&self, Parameters(t): Parameters<Entrenamiento>) -> Result<String, String> {
        self.post("jobs/train", &t).await
    }

    #[tool(
        description = "Busca los mejores hiperparámetros y entrena el modelo final, que solo sustituye al que hubiera igual si \
            su F1 supera la referencia sin modelo. Puede tardar horas: empieza con pocas pruebas. Devuelve el id del trabajo, \
            míralo con `trabajo`",
        annotations(read_only_hint = false, destructive_hint = true)
    )]
    async fn optimizar(&self, Parameters(o): Parameters<Optimizacion>) -> Result<String, String> {
        self.post("jobs/optimize", &o).await
    }

    #[tool(
        description = "Cancela un trabajo en cola o en marcha",
        annotations(read_only_hint = false, destructive_hint = true, idempotent_hint = true)
    )]
    async fn cancelar_trabajo(&self, Parameters(t): Parameters<Trabajo>) -> Result<String, String> {
        self.post(&format!("jobs/{}/cancel", t.id), &()).await
    }
}

#[tool_handler(
    router = self.router,
    name = "cryptoapp",
    instructions = "Paper trading de CryptoApp (dinero ficticio, nunca real). Consulta antes de actuar: usa `estrategias` \
        y `wallets` para obtener los ids. Cambia algo solo cuando el usuario lo pida. Los trabajos largos devuelven un id: \
        no lo consultes en bucle."
)]
impl ServerHandler for CryptoApp {}

impl CryptoApp {
    /// `secrets`: carpeta para las contraseñas nuevas; None = solo consultas.
    fn new(url: &str, token: String, secrets: Option<PathBuf>) -> Result<Self, reqwest::Error> {
        let mut router = Self::consultas();
        if secrets.is_some() {
            router.merge(Self::control());
        }
        Ok(Self {
            // Lanzar una estrategia espera a que arranque su motor Python.
            http: Client::builder().timeout(Duration::from_secs(60)).build()?,
            url: url.trim_end_matches('/').to_owned(),
            token,
            secrets: secrets.unwrap_or_default(),
            router,
        })
    }

    async fn get(&self, path: &str) -> Result<String, String> {
        self.call(Method::GET, path, None).await
    }

    async fn post(&self, path: &str, body: &impl Serialize) -> Result<String, String> {
        let body = serde_json::to_value(body).map_err(|e| e.to_string())?;
        self.call(Method::POST, path, Some(body)).await
    }

    /// Cuerpo de la respuesta, o el motivo del fallo: vuelve como error de la herramienta, no del protocolo.
    async fn call(&self, method: Method, path: &str, body: Option<Value>) -> Result<String, String> {
        let es_post = method == Method::POST;
        let mut request = self
            .http
            .request(method, format!("{}/{path}", self.url))
            .bearer_auth(&self.token);
        if let Some(body) = body {
            request = request.json(&body);
        }
        // Un POST que llegó a salir puede haberse aplicado aunque no haya respuesta: repetirlo a ciegas lo duplica.
        let puede_haberse_aplicado =
            es_post.then_some("Sin respuesta de CryptoApp: puede haberse aplicado; consulta antes de repetir");
        let response = request.send().await.map_err(|e| match puede_haberse_aplicado {
            Some(aviso) if !e.is_connect() => aviso.to_owned(),
            _ => format!(
                "CryptoApp no responde en {}: ¿está en marcha y con la API habilitada? ({})",
                self.url,
                e.without_url()
            ),
        })?;
        let status = response.status();
        let text = response.text().await.map_err(|e| match puede_haberse_aplicado {
            Some(aviso) => aviso.to_owned(),
            None => e.without_url().to_string(),
        })?;
        if status.is_success() {
            return Ok(text);
        }
        let reason = serde_json::from_str::<Value>(&text)
            .ok()
            .and_then(|v| v["error"].as_str().map(str::to_owned));
        Err(format!("HTTP {}: {}", status.as_u16(), reason.unwrap_or(text)))
    }
}

/// Contraseña aleatoria ya guardada en `<dir>/usuario-<nombre>.password`, legible solo por el dueño.
fn new_password(dir: &Path, name: &str) -> Result<(PathBuf, String), String> {
    // El nombre acaba en una ruta: las mismas letras que admite la API, así que no puede salirse de la carpeta.
    if name.is_empty() || !name.chars().all(|c| c.is_ascii_alphanumeric() || "_.-".contains(c)) {
        return Err("nombre inválido: usa letras, números, '_', '.' o '-'".into());
    }
    let path = dir.join(format!("usuario-{name}.password"));
    let write = || {
        let mut random = [0u8; 24];
        File::open("/dev/urandom")?.read_exact(&mut random)?;
        let password: String = random.iter().map(|b| format!("{b:02x}")).collect();
        let mut file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&path)?;
        writeln!(file, "{password}")?;
        Ok(password)
    };
    let password = write().map_err(|e: std::io::Error| format!("{}: {e}", path.display()))?;
    Ok((path, password))
}

/// Token del fichero que indica la variable, o None si no está definida. Un fichero ilegible o vacío es un error.
fn token_from(variable: &str) -> Result<Option<String>, Box<dyn Error>> {
    let Ok(path) = env::var(variable) else { return Ok(None) };
    let token = fs::read_to_string(&path)
        .map_err(|e| format!("{variable}={path}: {e}"))?
        .trim()
        .to_owned();
    if token.is_empty() {
        return Err(format!("{variable}={path}: el fichero está vacío").into());
    }
    Ok(Some(token))
}

#[tokio::main(flavor = "current_thread")]
async fn main() -> Result<(), Box<dyn Error>> {
    let url = env::var("CRYPTOAPP_API_URL").unwrap_or_else(|_| "http://127.0.0.1:8080/api/v1".into());
    let control = token_from("CRYPTOAPP_API_CONTROL_TOKEN_FILE")?;
    let secrets = control.as_ref().and_then(|_| {
        let file = std::path::absolute(env::var_os("CRYPTOAPP_API_CONTROL_TOKEN_FILE")?).ok()?;
        Some(file.parent()?.to_owned())
    });
    let token = match control {
        Some(token) => token,
        None => token_from("CRYPTOAPP_API_TOKEN_FILE")?
            .ok_or("falta CRYPTOAPP_API_TOKEN_FILE (o CRYPTOAPP_API_CONTROL_TOKEN_FILE para poder operar)")?,
    };
    CryptoApp::new(&url, token, secrets)?
        .serve(stdio())
        .await?
        .waiting()
        .await?;
    Ok(())
}

#[cfg(test)]
mod tests;
