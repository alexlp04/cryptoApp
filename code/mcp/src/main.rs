//! Servidor MCP (stdio) de CryptoApp: traduce herramientas a llamadas a su API REST.
//!
//! - `CRYPTOAPP_API_URL`: por defecto `http://127.0.0.1:8080/api/v1`.
//! - `CRYPTOAPP_API_TOKEN_FILE`: fichero con el token de consulta.
//! - `CRYPTOAPP_API_CONTROL_TOKEN_FILE`: fichero con el token de control. Sin él, las herramientas que cambian
//!   algo ni siquiera se ofrecen.
//!
//! stdout es el canal del protocolo: cualquier aviso va a stderr.

use std::{env, error::Error, fs, time::Duration};

use reqwest::{Client, Method};
use rmcp::{
    ServerHandler, ServiceExt,
    handler::server::{router::tool::ToolRouter, wrapper::Parameters},
    schemars::{self, JsonSchema},
    tool, tool_handler, tool_router,
    transport::stdio,
};
use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Clone)]
struct CryptoApp {
    http: Client,
    url: String,
    token: String,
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
}

#[tool_router(router = consultas)]
impl CryptoApp {
    #[tool(
        description = "Salud de la app: UP, o DOWN si alguna estrategia activa se quedó sin proceso",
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
}

#[tool_handler(
    router = self.router,
    name = "cryptoapp",
    instructions = "Paper trading de CryptoApp (dinero ficticio, nunca real). Consulta antes de actuar: usa `estrategias` \
        y `wallets` para obtener los ids. Lanza, para o reanuda solo cuando el usuario lo pida."
)]
impl ServerHandler for CryptoApp {}

impl CryptoApp {
    fn new(url: &str, token: String, control: bool) -> Result<Self, reqwest::Error> {
        let mut router = Self::consultas();
        if control {
            router.merge(Self::control());
        }
        Ok(Self {
            // Lanzar una estrategia espera a que arranque su motor Python.
            http: Client::builder().timeout(Duration::from_secs(60)).build()?,
            url: url.trim_end_matches('/').to_owned(),
            token,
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
        let mut request = self
            .http
            .request(method, format!("{}/{path}", self.url))
            .bearer_auth(&self.token);
        if let Some(body) = body {
            request = request.json(&body);
        }
        let response = request.send().await.map_err(|e| {
            format!(
                "CryptoApp no responde en {}: ¿está en marcha y con la API habilitada? ({})",
                self.url,
                e.without_url()
            )
        })?;
        let status = response.status();
        let text = response.text().await.map_err(|e| e.without_url().to_string())?;
        if status.is_success() {
            return Ok(text);
        }
        let reason = serde_json::from_str::<Value>(&text)
            .ok()
            .and_then(|v| v["error"].as_str().map(str::to_owned));
        Err(format!("HTTP {}: {}", status.as_u16(), reason.unwrap_or(text)))
    }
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
    let can_operate = control.is_some();
    let token = match control {
        Some(token) => token,
        None => token_from("CRYPTOAPP_API_TOKEN_FILE")?
            .ok_or("falta CRYPTOAPP_API_TOKEN_FILE (o CRYPTOAPP_API_CONTROL_TOKEN_FILE para poder operar)")?,
    };
    CryptoApp::new(&url, token, can_operate)?
        .serve(stdio())
        .await?
        .waiting()
        .await?;
    Ok(())
}

#[cfg(test)]
mod tests;
