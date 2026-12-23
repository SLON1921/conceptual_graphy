ALTER TABLE wiki_cache
    ADD COLUMN nouns TEXT[],
    ADD COLUMN external_urls TEXT[],
    ADD COLUMN external_urls_count INT CHECK (external_urls_count >= 0),
    ADD COLUMN details_fetched_at TIMESTAMPTZ,
    ADD COLUMN selected_at TIMESTAMPTZ;

COMMENT ON COLUMN wiki_cache.links_count IS 'Внутренние ссылки статьи (-1 означает неизвестно)';
COMMENT ON COLUMN wiki_cache.words_count IS 'Число Unicode code points полного plain-text extract (-1 означает неизвестно)';

CREATE INDEX idx_wiki_cache_url_fetched
    ON wiki_cache (url, details_fetched_at DESC) WHERE details_fetched_at IS NOT NULL;

CREATE TABLE wiki_search_cache (
    search_key TEXT PRIMARY KEY,
    candidates TEXT NOT NULL CHECK (octet_length(candidates) <= 131072),
    fetched_at TIMESTAMPTZ NOT NULL
);
