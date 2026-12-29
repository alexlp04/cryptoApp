use std::{
    io::{Read, Write},
    net::TcpListener,
    thread::{self, JoinHandle},
};

use rmcp::{RoleClient, model::CallToolRequestParams, service::RunningService};
use serde_json::json;

use super::*;

/// API de mentira para una sola petición: devuelve su URL y, al terminar, la petición recibida.
fn fake_api(status: &str, body: &str) -> (String, JoinHandle<String>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}/api/v1", listener.local_addr().unwrap());
    let reply = format!(
        "HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    let handle = thread::spawn(move || {
        let (mut socket, _) = listener.accept().unwrap();
        let mut request = Vec::new();
        let mut chunk = [0; 4096];
        loop {
            let n = socket.read(&mut chunk).unwrap();
            request.extend_from_slice(&chunk[..n]);
            let text = String::from_utf8_lossy(&request).to_lowercase();
            if let Some((head, body)) = text.split_once("\r\n\r\n") {
                let length = head
                    .lines()
                    .find_map(|l| l.strip_prefix("content-length: "))
                    .map_or(0, |n| n.parse().unwrap());
                if body.len() >= length {
                    break;
                }
            }
        }
        socket.write_all(reply.as_bytes()).unwrap();
        String::from_utf8(request).unwrap()
    });
    (url, handle)
}

/// Cliente MCP de verdad hablando con el servidor por una tubería en memoria.
async fn connect(url: &str, control: bool) -> RunningService<RoleClient, ()> {
    let (server_side, client_side) = tokio::io::duplex(65536);
    let server = CryptoApp::new(url, "secreto".into(), control).unwrap();
    tokio::spawn(async move { server.serve(server_side).await.unwrap().waiting().await });
    ().serve(client_side).await.unwrap()
}

async fn call(client: &RunningService<RoleClient, ()>, name: &'static str, args: Value) -> (bool, String) {
    let params = CallToolRequestParams::new(name).with_arguments(args.as_object().unwrap().clone());
    let result = client.call_tool(params).await.unwrap();
    let text = result
        .content
        .iter()
        .filter_map(|c| c.as_text())
        .map(|t| t.text.as_str())
        .collect();
    (result.is_error.unwrap_or(false), text)
}

#[tokio::test]
async fn sin_token_de_control_solo_se_ofrecen_consultas() {
    let tools = connect("http://127.0.0.1:1", false)
        .await
        .list_all_tools()
        .await
        .unwrap();

    assert_eq!(tools.len(), 6);
    assert!(
        tools
            .iter()
            .all(|t| t.annotations.as_ref().unwrap().read_only_hint == Some(true))
    );
}

#[tokio::test]
async fn con_token_de_control_se_ofrecen_tambien_las_operaciones() {
    let tools = connect("http://127.0.0.1:1", true)
        .await
        .list_all_tools()
        .await
        .unwrap();
    let mut operaciones: Vec<_> = tools
        .iter()
        .filter(|t| t.annotations.as_ref().unwrap().read_only_hint != Some(true))
        .map(|t| &*t.name)
        .collect();
    operaciones.sort_unstable();

    assert_eq!(
        operaciones,
        [
            "crear_wallet",
            "lanzar_estrategia",
            "parar_estrategia",
            "reanudar_estrategia"
        ]
    );
}

#[tokio::test]
async fn una_consulta_llama_a_su_ruta_con_el_token_y_devuelve_el_cuerpo() {
    let (url, api) = fake_api("200 OK", r#"[{"id":5}]"#);

    let (error, text) = call(
        &connect(&url, false).await,
        "posiciones",
        json!({"id": 3, "cerradas": true}),
    )
    .await;

    assert!(!error);
    assert_eq!(text, r#"[{"id":5}]"#);
    let request = api.join().unwrap();
    assert!(
        request.starts_with("GET /api/v1/strategies/3/positions?state=closed "),
        "{request}"
    );
    assert!(
        request.to_lowercase().contains("authorization: bearer secreto"),
        "{request}"
    );
}

#[tokio::test]
async fn lanzar_manda_los_campos_con_los_nombres_de_la_api() {
    let (url, api) = fake_api("201 Created", "{}");
    let args = json!({"estrategia": "BreakoutStrategy", "timeframe": "12h", "simbolos": ["BTCUSDT"], "walletId": 3,
                      "capital": 10000, "riesgo": 0.02});

    call(&connect(&url, true).await, "lanzar_estrategia", args).await;

    let request = api.join().unwrap();
    let body: Value = serde_json::from_str(request.split_once("\r\n\r\n").unwrap().1).unwrap();
    assert!(request.starts_with("POST /api/v1/strategies "), "{request}");
    assert_eq!(
        (&body["walletId"], &body["riesgo"], &body["modelo"]),
        (&json!(3), &json!(0.02), &Value::Null)
    );
}

#[tokio::test]
async fn un_rechazo_de_la_api_llega_con_su_motivo_como_error_de_la_herramienta() {
    let (url, _api) = fake_api("400 Bad Request", r#"{"error":"la estrategia 7 está TERMINADA"}"#);

    let (error, text) = call(&connect(&url, true).await, "reanudar_estrategia", json!({"id": 7})).await;

    assert!(error);
    assert_eq!(text, "HTTP 400: la estrategia 7 está TERMINADA");
}

#[tokio::test]
async fn con_la_app_apagada_se_explica_y_el_servidor_sigue_vivo() {
    let client = connect("http://127.0.0.1:1", false).await;

    let (error, text) = call(&client, "estado", json!({})).await;

    assert!(error && text.contains("no responde"), "{text}");
    assert_eq!(client.list_all_tools().await.unwrap().len(), 6);
}
