-- Links the chatbot wrote that no tool result backed (an invented job id, an external URL), taken out of the reply.
ALTER TABLE chat_turn_log ADD COLUMN IF NOT EXISTS ungrounded_links INT NOT NULL DEFAULT 0;
