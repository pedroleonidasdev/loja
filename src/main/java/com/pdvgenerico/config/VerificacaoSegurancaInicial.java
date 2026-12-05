package com.pdvgenerico.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Confere, na hora em que o servidor sobe, se algum valor "de fábrica" (público, escrito no
 * código-fonte) ainda está em uso e avisa no log. Só avisa: nunca impede o servidor de subir,
 * para não derrubar a loja por causa de uma variável de ambiente esquecida.
 */
@Component
public class VerificacaoSegurancaInicial {

    private static final Logger log = LoggerFactory.getLogger(VerificacaoSegurancaInicial.class);
    private static final String JWT_PADRAO_PREFIXO = "troque-esta-chave-secreta";

    @Value("${app.jwt.secret:}")
    private String jwtSecret;

    @Value("${spring.datasource.password:}")
    private String senhaBanco;

    @Value("${spring.jpa.hibernate.ddl-auto:}")
    private String ddlAuto;

    @PostConstruct
    void verificar() {
        if (jwtSecret.startsWith(JWT_PADRAO_PREFIXO)) {
            log.warn("SEGURANÇA: JWT_SECRET não foi definido — está usando a chave padrão do código-fonte, que é pública. "
                    + "Quem a conhece consegue gerar um login válido. Defina JWT_SECRET (64+ caracteres aleatórios) no servidor.");
        } else if (jwtSecret.length() < 32) {
            log.warn("SEGURANÇA: JWT_SECRET tem menos de 32 caracteres. Use uma chave longa e aleatória.");
        }

        if (senhaBanco.isBlank() || "admin".equals(senhaBanco)) {
            log.warn("SEGURANÇA: o banco está usando a senha padrão (ou vazia). Defina DB_PASSWORD no servidor.");
        }

        if ("update".equalsIgnoreCase(ddlAuto) || "create".equalsIgnoreCase(ddlAuto) || "create-drop".equalsIgnoreCase(ddlAuto)) {
            log.info("Banco: DDL_AUTO={} — o Hibernate altera as tabelas sozinho a cada deploy. "
                    + "Veja docs/BANCO-DE-DADOS.md para migrar para Flyway com segurança.", ddlAuto);
        }
    }
}
