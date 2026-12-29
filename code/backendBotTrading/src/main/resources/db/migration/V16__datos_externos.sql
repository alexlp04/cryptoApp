-- Datos externos con la fecha en que se conocieron (visto_en, milisegundos UTC). Un dato corregido añade otra fila.
CREATE TABLE dato_externo (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    nombre VARCHAR(40) NOT NULL,
    moneda VARCHAR(10) NOT NULL,
    fecha DATE NOT NULL,
    valor DOUBLE NOT NULL,
    visto_en BIGINT NOT NULL,
    CONSTRAINT uk_dato_externo UNIQUE (nombre, moneda, fecha, visto_en)
) DEFAULT CHARSET=utf8mb4;

-- Titulares y hilos de foro. El texto lo escribe cualquiera: no sale por la API.
CREATE TABLE titular (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    fuente VARCHAR(20) NOT NULL,
    id_origen VARCHAR(255) NOT NULL,
    publicado BIGINT NOT NULL,
    visto_en BIGINT NOT NULL,
    texto VARCHAR(500) NOT NULL,
    respuestas INT NOT NULL,
    CONSTRAINT uk_titular UNIQUE (fuente, id_origen)
) DEFAULT CHARSET=utf8mb4;
