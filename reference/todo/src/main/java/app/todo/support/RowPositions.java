package app.todo.support;

import org.bson.Document;
import org.springframework.data.mongodb.core.mapping.event.BeforeSaveCallback;
import org.springframework.stereotype.Component;

/** Stamps every row a projection saves with the position of the event being applied. */
@Component
public class RowPositions implements BeforeSaveCallback<Object> {

    @Override
    public Object onBeforeSave(Object entity, Document document, String collection) {
        Long position = Rows.applying();
        if (position != null) {
            document.put(Rows.POSITION, position);
        }
        return entity;
    }
}
