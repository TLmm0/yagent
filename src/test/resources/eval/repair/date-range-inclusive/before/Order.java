import java.time.LocalDate;

public record Order(String id, LocalDate placedOn, long amountCents) {
}
