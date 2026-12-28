# CI, atualizações de dependências e releases

O desenvolvimento e as tags de prévia/beta ficam na `dev`. Releases estáveis
são revisadas na `main` antes de criar uma tag estável. O Converter possui
pacote Android e identidade de assinatura próprios; nunca reutilize a chave
do player Wavefold.

## Verificações automáticas

Pushes nas duas branches e pull requests para qualquer uma delas executam
o mesmo pipeline CI, sem credenciais de assinatura. São verificados ícones,
traduções e placeholders, política de release/pipeline, testes unitários compartilhados e lint das duas
variantes Android, assinatura do APK, versão exata, permissões restritas (rede apenas para atualizações) e ABIs
do conversor nativo. Os testes de codec usam conversões MP3/FLAC sintéticas
com metadados e capas. Cada execução também verifica a assinatura de release
com chave descartável criada naquele momento, inclusive a rejeição de uma
impressão digital de certificado incorreta. A chave e o APK descartáveis são
apagados e nunca publicados.

O build de release sem assinatura é gerado na revisão testada. Ainda são
necessários testes em aparelhos físicos (especialmente permissões de documentos,
reprodução dos arquivos convertidos, notificações/segundo plano e desempenho)
antes de qualificar uma release.

O Dependabot cria pull requests semanais de Gradle e GitHub Actions para
`dev`. A configuração precisa existir também na branch padrão do
repositório; revise as alterações e aguarde CI verde antes de integrá-las.
Atualizações menores/correções são agrupadas; atualizações maiores são separadas.

## Tags de release

Exemplos: `v0.10-beta`, `v0.10-beta.1`, `v0.11-preview.1` para pré-releases,
`v0.10` ou `v0.10.1` para versões estáveis. Removido o prefixo `v`, a tag
deve ser exatamente o `versionName` do app; incremente o `versionCode` a cada
versão instalável. O pipeline exige commit de beta/prévia no histórico da
`dev` e commit estável no da `main`. Somente o envio de uma tag pode assinar
ou publicar. Aguarde a conclusão dos workflows e só crie uma tag de revisão
validada com a publicação autorizada.

## Configuração independente da assinatura

Nas configurações do repositório GitHub, crie os ambientes `converter-beta`
e `converter-release`, com proteção/revisores de implantação quando suportado.
Restrinja cada ambiente às tags do canal correspondente. Configure estes
**segredos de ambiente** de forma segura em cada canal desejado:

- `CONVERTER_SIGNING_KEY`: keystore privado exclusivo do Converter em base64
- `CONVERTER_STORE_PASSWORD`: senha do keystore
- `CONVERTER_KEY_ALIAS`: alias da chave
- `CONVERTER_KEY_PASSWORD`: senha da chave privada

Defina a **variável de ambiente** `CONVERTER_EXPECTED_CERT_SHA256` com a
impressão digital do certificado esperado. Use a mesma identidade de assinatura
preservada do Converter entre canais se um APK precisar atualizar outro.
Nunca coloque credenciais, keystore ou senhas no Git, em releases ou no chat.
Não utilize chave de teste/debug em releases.

Configuração ausente, metadados inválidos, certificado divergente, diferença
entre tag e versão ou qualquer teste com falha impedem a publicação. O job de
assinatura não disponibiliza o APK antes das validações. O job subsequente
recebe apenas o APK verificado e seus checksums; confirma que a tag remota
continua apontando para o commit testado antes de criar a release do GitHub
com notas geradas. Betas/prévias são marcadas como pré-releases e releases
existentes nunca são substituídas automaticamente.
