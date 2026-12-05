package com.pdvgenerico.repository;

import com.pdvgenerico.model.Produto;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ProdutoRepository extends JpaRepository<Produto, Long> {

    /**
     * Trava as linhas dos produtos (SELECT ... FOR UPDATE) até o fim da transação, sempre em ordem
     * de id (evita deadlock entre duas vendas com os mesmos produtos em ordens diferentes).
     * Chame no INÍCIO do método transacional, antes de carregar esses produtos de outro jeito:
     * assim a conferência e a baixa de estoque enxergam o valor mais recente e duas vendas
     * simultâneas do mesmo produto não se sobrescrevem.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM Produto p WHERE p.id IN :ids ORDER BY p.id")
    List<Produto> bloquearParaAtualizacao(@Param("ids") Collection<Long> ids);

    // "left join fetch" traz a categoria já na mesma consulta (evita N+1 e evita
    // que a categoria venha null na resposta por causa do lazy loading do Hibernate)
    @Query("SELECT p FROM Produto p LEFT JOIN FETCH p.categoria WHERE p.id = :id")
    Optional<Produto> findById(@Param("id") Long id);

    @Query("SELECT p FROM Produto p LEFT JOIN FETCH p.categoria WHERE p.codigoBarras = :codigoBarras")
    Optional<Produto> findByCodigoBarras(@Param("codigoBarras") String codigoBarras);

    @Query("SELECT p FROM Produto p LEFT JOIN FETCH p.categoria " +
            "WHERE p.ativo = true AND LOWER(p.nome) LIKE LOWER(CONCAT('%', :nome, '%'))")
    List<Produto> findByNomeContainingIgnoreCaseAndAtivoTrue(@Param("nome") String nome);

    @Query("SELECT p FROM Produto p LEFT JOIN FETCH p.categoria " +
            "WHERE p.ativo = true AND p.precoVenda = :preco")
    List<Produto> findByPrecoVendaAndAtivoTrue(@Param("preco") BigDecimal preco);

    @Query("SELECT p FROM Produto p LEFT JOIN FETCH p.categoria WHERE p.ativo = true")
    List<Produto> findByAtivoTrue();

    @Query("SELECT p FROM Produto p LEFT JOIN FETCH p.categoria " +
            "WHERE p.quantidadeEstoque <= :estoqueMinimo AND p.ativo = true")
    List<Produto> findByQuantidadeEstoqueLessThanEqualAndAtivoTrue(@Param("estoqueMinimo") Integer estoqueMinimo);
}
