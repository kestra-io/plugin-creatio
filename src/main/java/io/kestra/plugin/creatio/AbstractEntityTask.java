package io.kestra.plugin.creatio;

import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractEntityTask extends AbstractCreatioTask {
    @Schema(
        title = "Entity",
        description = """
            Name of the entity to work on, standard or custom, for example `Contact`, `Account` or `UsrMyObject`. \
            With `odataVersion: V3` the `Collection` suffix is added for you (`Contact` becomes `ContactCollection`), unless the name already ends with it."""
    )
    @NotNull
    @PluginProperty(group = "main")
    protected Property<String> entity;

    protected String renderEntity(RunContext runContext) throws Exception {
        return CreatioConnection.validEntity(runContext.render(entity).as(String.class).orElse(null));
    }
}
