# Claude, me ouve?

Assistente de voz para Android estilo Jarvis. Fica ouvindo a palavra de ativação (inclusive com a tela bloqueada), responde por voz com o Claude e executa ações no celular.

## Como instalar
1. Baixe o `ClaudeMeOuve.apk` na aba **Releases** deste repositório (pelo celular, logado no GitHub).
2. Abra o arquivo e permita "instalar apps desconhecidos" para o navegador quando o Android pedir.
3. Abra o app e cole as duas chaves:
   - **Anthropic**: crie em https://platform.claude.com (Settings > API Keys). Precisa de crédito (mínimo US$ 5).
   - **Picovoice**: crie grátis em https://console.picovoice.ai (AccessKey).
4. Toque nos botões de permissão: bateria, sobrepor a outros apps, ligar/contatos.
5. Toque em **Ligar**. Diga **"Jarvis"** e comece a falar.

## Palavra "Claude, me ouve"
No https://console.picovoice.ai, vá em Porcupine Wake Word, escolha idioma **Portuguese**, digite `Claude me ouve` (se não aceitar "Claude", tente `Clóde me ouve`), plataforma **Android**, e baixe o `.ppn`. No app, toque em **Carregar arquivo da palavra (.ppn)**.

## O que ele faz
Abrir apps, ligar, WhatsApp com mensagem pronta, alarme, timer, mapa/rota, pesquisa no Google, lanterna. Antes de ligar ou mandar mensagem ele pede a sua confirmação por voz.

Para encerrar a conversa: "tchau", "valeu, é só isso" ou "pode descansar".
