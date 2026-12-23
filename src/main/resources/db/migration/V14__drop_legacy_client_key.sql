-- A V13 levou a chave de cada cliente para api_keys e deixou estas colunas uma versão a mais, só para a anterior
-- continuar autenticando durante a troca. Nenhum código lê ou grava mais nelas; a partir daqui não dá para voltar
-- para uma versão anterior à V13 sem restaurar backup.
ALTER TABLE api_clients DROP COLUMN key_hash, DROP COLUMN admin;
