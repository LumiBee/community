package com.lumibee.hive.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.security.Principal;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.lumibee.hive.controller.ArticleController;
import com.lumibee.hive.controller.SearchController;
import com.lumibee.hive.dto.ArticleDetailsDTO;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.ArticleDocument;
import com.lumibee.hive.model.User;
import com.lumibee.hive.service.ArticleRepository;
import com.lumibee.hive.service.ArticleService;
import com.lumibee.hive.service.UserService;

@ExtendWith(MockitoExtension.class)
class SecurityAndFallbackTest {

    @Mock
    private ArticleService articleService;

    @Mock
    private UserService userService;

    @InjectMocks
    private ArticleController articleController;

    @Mock
    private ArticleRepository articleRepository;

    @Mock
    private ArticleMapper articleMapper;

    @InjectMocks
    private SearchController searchController;

    @Test
    void userRoleShouldMapToSpringSecurityAuthorities() {
        User admin = new User();
        admin.setRole(User.UserRole.admin);
        assertTrue(admin.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority())));

        User regular = new User();
        regular.setRole(null);
        assertTrue(regular.getAuthorities().stream().anyMatch(a -> "ROLE_REGULAR".equals(a.getAuthority())));
    }

    @Test
    void anonymousUserCannotReadUnpublishedDraftById() {
        ArticleDetailsDTO draft = new ArticleDetailsDTO();
        draft.setArticleId(10);
        draft.setUserId(1L);
        draft.setStatus(Article.ArticleStatus.draft);

        when(articleService.getArticleById(10)).thenReturn(draft);
        when(userService.getCurrentUserFromPrincipal(null)).thenReturn(null);

        ResponseEntity<ArticleDetailsDTO> response = articleController.getArticleById(10, null);
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }

    @Test
    void nonAuthorCannotReadUnpublishedDraftById() {
        ArticleDetailsDTO draft = new ArticleDetailsDTO();
        draft.setArticleId(11);
        draft.setUserId(1L);
        draft.setStatus(Article.ArticleStatus.draft);

        User other = new User();
        other.setId(2L);
        Principal principal = () -> "other";

        when(articleService.getArticleById(11)).thenReturn(draft);
        when(userService.getCurrentUserFromPrincipal(principal)).thenReturn(other);

        ResponseEntity<ArticleDetailsDTO> response = articleController.getArticleById(11, principal);
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }

    @Test
    void authorCanReadOwnDraftById() {
        ArticleDetailsDTO draft = new ArticleDetailsDTO();
        draft.setArticleId(12);
        draft.setUserId(1L);
        draft.setStatus(Article.ArticleStatus.draft);

        User author = new User();
        author.setId(1L);
        Principal principal = () -> "author";

        when(articleService.getArticleById(12)).thenReturn(draft);
        when(userService.getCurrentUserFromPrincipal(principal)).thenReturn(author);

        ResponseEntity<ArticleDetailsDTO> response = articleController.getArticleById(12, principal);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(12, response.getBody().getArticleId());
    }

    @Test
    void searchControllerShouldFallbackToMysqlWhenElasticsearchIsDown() {
        when(articleRepository.findByTitleOrContentWithPrefix("Spring"))
                .thenThrow(new RuntimeException("Connection refused"));

        Article article = new Article();
        article.setArticleId(99);
        article.setTitle("Spring Boot 实战");
        article.setSlug("spring-boot");
        article.setStatus(Article.ArticleStatus.published);
        when(articleMapper.selectList(any())).thenReturn(List.of(article));

        ResponseEntity<List<ArticleDocument>> response = searchController.search("Spring");
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(1, response.getBody().size());
        assertEquals("Spring Boot 实战", response.getBody().get(0).getTitle());
    }
}
