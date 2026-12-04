# Claude, me ouve?

Assistente de voz para Android estilo Jarvis. Fica ouvindo a palavra de ativação (inclusive com a tela bloqueada), responde por voz com o Claude e executa ações no celular.

## Como instalar
1. Baixe o `ClaudeMeOuve.apk` na aba **Releases** deste repositório (pelo celular, logado no GitHub).
2. Abra o arquivo e permita "instalar apps desconhecidos" para o navegador quando o Android pedir.
3. Abra o app e cole a chave da **Anthropic** (crie em https://platform.claude.com, Settings > API Keys; precisa de crédito, mínimo US$ 5).
4. Toque nos botões de permissão: bateria, sobrepor a outros apps, ligar/contatos.
5. Toque em **Ligar**. Diga **"Claude, me ouve?"**, espere o bip e fale.

## Palavra de ativação
Reconhecimento offline com Vosk (modelo pequeno em português), sem cadastro. Ele reage a "me ouve" em qualquer frase.

## O que ele faz
Abrir apps, ligar, WhatsApp com mensagem pronta, alarme, timer, mapa/rota, pesquisa no Google, lanterna. Antes de ligar ou mandar mensagem ele pede a sua confirmação por voz.

Para encerrar a conversa: "tchau", "valeu, é só isso" ou "pode descansar".
